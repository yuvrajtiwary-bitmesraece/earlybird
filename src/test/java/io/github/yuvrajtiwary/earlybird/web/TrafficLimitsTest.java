package io.github.yuvrajtiwary.earlybird.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import io.github.yuvrajtiwary.earlybird.common.AdminAlerts;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

/** Issue #56: floods are refused per address, and everyone together stays within the bandwidth budget. */
class TrafficLimitsTest {

    private final AtomicLong nanos = new AtomicLong(1_000_000_000L);
    private final AdminAlerts admin = mock(AdminAlerts.class);
    private final SimpleMeterRegistry meters = new SimpleMeterRegistry();
    private final OutboundBudget outbound = new OutboundBudget(java.time.Clock.systemUTC(), 1_000_000);
    private final TrafficLimits limits = new TrafficLimits(() -> admin, () -> meters, () -> outbound, nanos::get);

    private MockHttpServletResponse get(String path, String cloudflareIp, String forwardedFor) throws Exception {
        return get(path, cloudflareIp, forwardedFor, null);
    }

    private MockHttpServletResponse get(String path, String cloudflareIp, String forwardedFor, String userAgent)
            throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", path);
        request.setRemoteAddr("10.0.0.7"); // Render's proxy
        if (userAgent != null) {
            request.addHeader("User-Agent", userAgent);
        }
        if (cloudflareIp != null) {
            request.addHeader("CF-Connecting-IP", cloudflareIp);
        }
        if (forwardedFor != null) {
            request.addHeader("X-Forwarded-For", forwardedFor);
        }
        MockHttpServletResponse response = new MockHttpServletResponse();
        limits.doFilter(request, response, new MockFilterChain());
        return response;
    }

    private void advanceSeconds(double seconds) {
        nanos.addAndGet((long) (seconds * 1e9));
    }

    @Test
    void anAddressGetsABurstOfPagesThenOneASecond() throws Exception {
        for (int i = 0; i < 60; i++) {
            assertThat(get("/stats", "203.0.113.5", null).getStatus()).as("request %d", i + 1).isEqualTo(200);
        }
        MockHttpServletResponse refused = get("/api/public/stats", "203.0.113.5", null);
        assertThat(refused.getStatus()).isEqualTo(429);
        assertThat(refused.getHeader("Retry-After")).isEqualTo("1");
        assertThat(refused.getContentAsString()).contains("slow down");

        advanceSeconds(1);
        assertThat(get("/", "203.0.113.5", null).getStatus()).isEqualTo(200);
        assertThat(meters.counter("earlybird.web.refused", "kind", "page", "scope", "address").count()).isEqualTo(1);
    }

    @Test
    void addressesAreSeparateAndCloudflaresHeaderWins() throws Exception {
        for (int i = 0; i < 60; i++) {
            get("/", "203.0.113.5", "198.51.100.1");
        }
        assertThat(get("/", "203.0.113.5", "198.51.100.9").getStatus()).isEqualTo(429); // same Cloudflare address
        assertThat(get("/", "203.0.113.6", null).getStatus()).isEqualTo(200);           // another visitor
        assertThat(get("/", null, "198.51.100.1, 10.0.0.1").getStatus()).isEqualTo(200); // first forwarded entry
        assertThat(TrafficLimits.clientAddress(new MockHttpServletRequest())).isEqualTo("127.0.0.1"); // no headers
    }

    @Test
    void imagesAreLimitedHarderThanPages() throws Exception {
        for (int i = 0; i < 30; i++) {
            assertThat(get("/logos/acme.com.png?v=1", "203.0.113.5", null).getStatus()).isEqualTo(200);
        }
        MockHttpServletResponse refused = get("/cards/welcome.png?v=2", "203.0.113.5", null);
        assertThat(refused.getStatus()).isEqualTo(429);
        assertThat(refused.getHeader("Retry-After")).isEqualTo("10");
        assertThat(get("/stats", "203.0.113.5", null).getStatus()).isEqualTo(200); // pages have their own bucket
    }

    /**
     * Issue #184: a first visit to /live pulls in the page, its stylesheet, script and icon, and up to 100 logo tiles
     * (issue #94). They have their own, roomier allowance, so none is refused and the page burst stays untouched.
     */
    @Test
    void theFilesAPagePullsInHaveTheirOwnRoomierAllowance() throws Exception {
        assertThat(TrafficLimits.kindOf("/logos/mini/acme.com.png")).isEqualTo(TrafficLimits.Kind.STATIC);
        assertThat(TrafficLimits.kindOf("/img/stripe-card.png")).isEqualTo(TrafficLimits.Kind.STATIC);
        assertThat(TrafficLimits.kindOf("/style.css")).isEqualTo(TrafficLimits.Kind.STATIC);
        assertThat(TrafficLimits.kindOf("/live.js")).isEqualTo(TrafficLimits.Kind.STATIC);
        assertThat(TrafficLimits.kindOf("/favicon.ico")).isEqualTo(TrafficLimits.Kind.STATIC);
        assertThat(TrafficLimits.kindOf("/logos/acme.com.png")).isEqualTo(TrafficLimits.Kind.IMAGE);
        assertThat(TrafficLimits.kindOf("/cards/welcome.png")).isEqualTo(TrafficLimits.Kind.IMAGE);
        assertThat(TrafficLimits.kindOf("/live")).isEqualTo(TrafficLimits.Kind.PAGE);

        assertThat(get("/live", "203.0.113.9", null).getStatus()).isEqualTo(200);
        for (String file : new String[] {"/style.css", "/live.js", "/favicon.ico"}) {
            assertThat(get(file, "203.0.113.9", null).getStatus()).isEqualTo(200);
        }
        for (int i = 0; i < 100; i++) {
            assertThat(get("/logos/mini/acme" + i + ".com.png", "203.0.113.9", null).getStatus())
                    .as("tile %d", i + 1).isEqualTo(200);
        }
        for (int i = 0; i < 59; i++) { // the rest of the page burst is still there
            assertThat(get("/live", "203.0.113.9", null).getStatus()).as("page %d", i + 2).isEqualTo(200);
        }

        int left = (int) TrafficLimits.STATIC_PER_ADDRESS.capacity() - 103;
        for (int i = 0; i < left; i++) {
            get("/logos/mini/more" + i + ".com.png", "203.0.113.9", null);
        }
        MockHttpServletResponse refused = get("/logos/mini/last.com.png", "203.0.113.9", null);
        assertThat(refused.getStatus()).isEqualTo(429);
        assertThat(meters.counter("earlybird.web.refused", "kind", "static", "scope", "address").count()).isEqualTo(1);
    }

    /** Issue #184: a path is judged as routing sees it, so a {@code ;} or {@code ..} can't dress it up as exempt. */
    @Test
    void pathsAreJudgedDecodedAndNormalised() throws Exception {
        for (int i = 0; i < 60; i++) {
            get("/live", "203.0.113.5", null);
        }
        assertThat(get("/actuator/..;/live", "203.0.113.5", null).getStatus()).isEqualTo(429);
        assertThat(get("/internal/../live", "203.0.113.5", null).getStatus()).isEqualTo(429);
        assertThat(get("/actuator/health/liveness", "203.0.113.5", null).getStatus()).isEqualTo(200);
    }

    @Test
    void telegramsPreviewFetcherSkipsTheAddressLimitForImagesButNotTheBudget() throws Exception {
        String telegram = "TelegramBot (like TwitterBot)";
        int images = (int) TrafficLimits.IMAGES_FOR_EVERYONE.capacity();
        for (int i = 0; i < images; i++) { // a burst of new alerts, each with a new logo, all from one address
            assertThat(get("/logos/company-" + i + ".png?v=1", "149.154.161.10", null, telegram).getStatus())
                    .as("logo %d", i + 1).isEqualTo(200);
        }
        assertThat(get("/logos/one-more.png?v=1", "149.154.161.10", null, telegram).getStatus()).isEqualTo(503);

        for (int i = 0; i < 60; i++) { // pages: the per-address limit still applies to it
            get("/", "149.154.161.10", null, telegram);
        }
        assertThat(get("/", "149.154.161.10", null, telegram).getStatus()).isEqualTo(429);
    }

    @Test
    void webhooksJobsAndHealthChecksAreNeverLimited() throws Exception {
        for (int i = 0; i < 500; i++) {
            assertThat(get("/telegram/webhook", "149.154.167.220", null).getStatus()).isEqualTo(200);
            assertThat(get("/internal/tick", "34.1.2.3", null).getStatus()).isEqualTo(200);
            assertThat(get("/actuator/health/liveness", "10.0.0.2", null).getStatus()).isEqualTo(200);
        }
    }

    @Test
    void everyoneTogetherStaysWithinTheDailyBudgetAndTheAdminIsTold() throws Exception {
        int images = (int) TrafficLimits.IMAGES_FOR_EVERYONE.capacity();
        for (int i = 0; i < images; i++) { // one image each from many addresses: only the shared budget applies
            assertThat(get("/logos/x.png", "visitor-" + i, null).getStatus()).isEqualTo(200);
        }
        MockHttpServletResponse busy = get("/logos/x.png", "203.0.113.99", null);
        assertThat(busy.getStatus()).isEqualTo(503);
        assertThat(Integer.parseInt(busy.getHeader("Retry-After"))).isGreaterThanOrEqualTo(60);
        get("/logos/x.png", "203.0.113.98", null);

        verify(admin, times(2)).notifyOncePerDay(eq("traffic-budget-image"), anyString()); // AdminAlerts dedupes per day
        assertThat(get("/", "203.0.113.99", null).getStatus()).isEqualTo(200); // pages have their own budget
    }

    /** Issue #143: once the web layer has sent its bytes for the day, pages and images wait for tomorrow. */
    @Test
    void pastTodaysBytesPagesAndImagesAreRefusedAndTheAdminIsTold() throws Exception {
        assertThat(get("/live", "203.0.113.9", null).getStatus()).isEqualTo(200);
        outbound.add(1_000_000);

        MockHttpServletResponse refused = get("/live", "203.0.113.9", null);
        assertThat(refused.getStatus()).isEqualTo(503);
        assertThat(refused.getHeader("Retry-After")).isEqualTo("600");
        assertThat(get("/cards/welcome.png", "203.0.113.10", null).getStatus()).isEqualTo(503);
        assertThat(get("/telegram/webhook", "203.0.113.11", null).getStatus()).as("never limited").isEqualTo(200);
        verify(admin, times(2)).notifyOncePerDay(eq("traffic-bytes"), anyString());
        assertThat(meters.counter("earlybird.web.refused", "kind", "page", "scope", "bytes").count()).isEqualTo(1);
    }
}
