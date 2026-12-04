package io.github.yuvrajtiwary.earlybird.web;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import io.github.yuvrajtiwary.earlybird.common.AdminAlerts;
import io.github.yuvrajtiwary.earlybird.common.RequestPaths;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.time.Duration;
import java.util.Locale;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Issue #56: limits on the public website, its API and the card and logo images, so a flood can't take the free-tier
 * service down or use up its 5 GB of monthly traffic (Render suspends the service past that).
 *
 * <ul>
 *   <li><b>Per address:</b> pages and API a burst of 60, then 1 a second; images a burst of 30, then 1 every 10
 *       seconds; the small year-cached files a page pulls in (logo tiles, pictures, stylesheet, script, icons) a
 *       burst of 300, then 5 a second (issue #184: /live alone links about 60 tiles). Over that: 429 with
 *       Retry-After. The address is {@code CF-Connecting-IP}, set by Render's Cloudflare edge, else the first
 *       {@code X-Forwarded-For} entry. Through the Netlify proxy that is Netlify's address, shared by its visitors.
 *   <li><b>Telegram's preview fetcher</b> skips the per-address limit for images: it downloads every new card and
 *       logo, from a few addresses, and a burst of new alerts would otherwise lose their logos. Its images still
 *       count toward the budget below, so pretending to be it gains nothing over using many addresses.
 *   <li><b>For everyone together:</b> budgets sized to the bandwidth, about 20,000 page views and 500 images a day
 *       with bursts on top. Past them: 503, and the admin hears once a day. Static files have no count of their
 *       own: they are small, and the byte budget below caps them.
 *   <li><b>Bytes</b> (issue #143): requests vary twentyfold in size (a 3 KB tile, a 70 KB card, an uncompressed
 *       /live), so the {@link OutboundBudget} also caps what the web layer actually sends in a day. Past it: 503 until
 *       00:00 UTC, and the admin hears once.
 *   <li><b>Never limited:</b> Telegram's webhook (secret-checked), {@code /internal/*} (QStash-signed) and
 *       {@code /actuator/*} (Render's health checks; the metrics need a token).
 * </ul>
 * Paths are judged decoded and normalised ({@link RequestPaths}), as routing sees them, so {@code /actuator;x/...}
 * can't pass for an exempt path or slip past one (issue #184). Buckets per address live in a bounded cache, so a flood from many addresses can't grow memory without limit.
 */
class TrafficLimits extends OncePerRequestFilter {

    enum Kind { PAGE, IMAGE, STATIC }

    record Rate(double capacity, double perSecond) {}

    static final Rate PAGE_PER_ADDRESS = new Rate(60, 1);
    static final Rate IMAGE_PER_ADDRESS = new Rate(30, 0.1);
    static final Rate STATIC_PER_ADDRESS = new Rate(300, 5);
    static final Rate PAGES_FOR_EVERYONE = new Rate(2_000, 20_000 / 86_400.0);
    static final Rate IMAGES_FOR_EVERYONE = new Rate(200, 500 / 86_400.0);
    static final int ADDRESSES_TRACKED = 20_000;

    private final Cache<String, Bucket> perAddress = Caffeine.newBuilder()
            .maximumSize(ADDRESSES_TRACKED)
            .expireAfterAccess(Duration.ofMinutes(15))
            .build();
    private final Bucket pages;
    private final Bucket images;
    private final Supplier<AdminAlerts> admin;
    private final Supplier<MeterRegistry> meters;
    private final Supplier<OutboundBudget> outbound;
    private final LongSupplier nanoTime;

    /**
     * The admin notifier and the meter registry are looked up when first needed, not here: servlet filters are built
     * while the web server starts, and taking them now would bind the application's settings before tests (and
     * anything else registered later) have added their values.
     */
    TrafficLimits(Supplier<AdminAlerts> admin, Supplier<MeterRegistry> meters, Supplier<OutboundBudget> outbound,
            LongSupplier nanoTime) {
        this.admin = admin;
        this.meters = meters;
        this.outbound = outbound;
        this.nanoTime = nanoTime;
        long now = nanoTime.getAsLong();
        this.pages = new Bucket(PAGES_FOR_EVERYONE, now);
        this.images = new Bucket(IMAGES_FOR_EVERYONE, now);
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        String path = RequestPaths.of(request);
        return path.startsWith("/telegram/") || path.startsWith("/internal/") || path.startsWith("/actuator/");
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        Kind kind = kindOf(RequestPaths.of(request));
        long now = nanoTime.getAsLong();
        if (!(kind == Kind.IMAGE && isTelegramPreview(request))) {
            String address = clientAddress(request);
            Bucket mine = perAddress.get(kind + " " + address, key -> new Bucket(switch (kind) {
                case PAGE -> PAGE_PER_ADDRESS;
                case IMAGE -> IMAGE_PER_ADDRESS;
                case STATIC -> STATIC_PER_ADDRESS;
            }, now));
            double wait = mine.take(now);
            if (wait > 0) {
                refuse(response, 429, wait, kind, "address", "Too many requests from your address. Please slow down.");
                return;
            }
        }
        if (outbound.get().spent()) {
            refuse(response, 503, 600, kind, "bytes", "EarlyBird is very busy right now. Please try again later.");
            admin.get().notifyOncePerDay("traffic-bytes", "<b>Website traffic budget reached</b>\nThe website sent its "
                    + OutboundBudget.DAILY_BYTES / (1024 * 1024) + " MB for today, so pages and images are refused with "
                    + "503 until 00:00 UTC. It keeps the service within Render's 5 GB a month.");
            return;
        }
        if (kind == Kind.STATIC) {
            chain.doFilter(request, response);
            return;
        }
        Bucket everyone = kind == Kind.IMAGE ? images : pages;
        double budgetWait = everyone.take(now);
        if (budgetWait > 0) {
            refuse(response, 503, Math.max(60, budgetWait), kind, "everyone",
                    "EarlyBird is very busy right now. Please try again in a few minutes.");
            admin.get().notifyOncePerDay("traffic-budget-" + kind.name().toLowerCase(Locale.ROOT),
                    "<b>Website traffic budget reached</b>\n"
                            + (kind == Kind.IMAGE ? "Card and logo images" : "Pages and API calls")
                            + " are being refused with 503 until the daily budget refills. It keeps the service within "
                            + "Render's 5 GB a month. Counts: <code>earlybird_web_refused_total</code> in /actuator/prometheus.");
            return;
        }
        chain.doFilter(request, response);
    }

    private void refuse(HttpServletResponse response, int status, double waitSeconds, Kind kind, String scope,
            String message) throws IOException {
        meters.get().counter("earlybird.web.refused", "kind", kind.name().toLowerCase(Locale.ROOT), "scope", scope).increment();
        response.setStatus(status);
        response.setHeader("Retry-After", String.valueOf((long) Math.ceil(waitSeconds)));
        response.setHeader("Cache-Control", "no-store");
        response.setContentType("text/plain;charset=UTF-8");
        response.getWriter().write(message);
    }

    /**
     * Cards and logo cards are images, with the tight image limits. The files a page pulls in are static: the small
     * logo tiles in job lists ({@code /logos/mini/}, about 3 KB, issue #94; /live shows up to 100 rows), the site's
     * pictures, stylesheet, script and icons. Browsers keep them, so a visitor fetches each once, but a first visit
     * fetches dozens at once, more than the page limit's burst (issue #184).
     */
    static Kind kindOf(String path) {
        if (path.startsWith("/logos/mini/") || path.startsWith("/img/") || path.equals("/style.css")
                || path.equals("/live.js") || path.equals("/favicon.ico") || path.equals("/apple-touch-icon.png")
                || path.equals("/robots.txt")) {
            return Kind.STATIC;
        }
        return path.startsWith("/cards/") || path.startsWith("/logos/") ? Kind.IMAGE : Kind.PAGE;
    }

    /** Telegram's link-preview fetcher, which sends {@code TelegramBot (like TwitterBot)}. */
    static boolean isTelegramPreview(HttpServletRequest request) {
        String agent = request.getHeader("User-Agent");
        return agent != null && agent.startsWith("TelegramBot");
    }

    /** The visitor's address: Cloudflare's header first (it overwrites any the client sent), then the proxy's. */
    static String clientAddress(HttpServletRequest request) {
        String cloudflare = request.getHeader("CF-Connecting-IP");
        if (cloudflare != null && !cloudflare.isBlank()) {
            return cloudflare.strip();
        }
        String forwarded = request.getHeader("X-Forwarded-For");
        if (forwarded != null && !forwarded.isBlank()) {
            return forwarded.split(",")[0].strip();
        }
        return request.getRemoteAddr();
    }

    /** A token bucket. */
    static final class Bucket {
        private final Rate rate;
        private double tokens;
        private long last;

        Bucket(Rate rate, long now) {
            this.rate = rate;
            this.tokens = rate.capacity();
            this.last = now;
        }

        /** Takes a token: 0 if there was one, else the seconds until there will be. */
        synchronized double take(long now) {
            tokens = Math.min(rate.capacity(), tokens + Math.max(0, now - last) / 1e9 * rate.perSecond());
            last = now;
            if (tokens >= 1) {
                tokens -= 1;
                return 0;
            }
            return (1 - tokens) / rate.perSecond();
        }
    }
}
