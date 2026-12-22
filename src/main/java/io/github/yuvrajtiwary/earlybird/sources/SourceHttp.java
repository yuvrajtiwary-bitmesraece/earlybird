package io.github.yuvrajtiwary.earlybird.sources;

import io.github.yuvrajtiwary.earlybird.sources.SourceException.Kind;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.composite.CompositeMeterRegistry;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.CookieHandler;
import java.net.CookieManager;
import java.net.CookiePolicy;
import java.net.URI;
import java.net.http.HttpClient;
import java.time.Duration;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import tools.jackson.core.JacksonException;
import tools.jackson.core.exc.JacksonIOException;

/**
 * The HTTP client every job source shares (spec section 3.6).
 *
 * <ul>
 *   <li>Timeouts: 5 s to connect, 20 s to read. Responses are gzip-compressed where the platform supports it.
 *   <li>At most {@value #MAX_PER_HOST} requests at once per host, so ~150 boards on virtual threads can't
 *       hammer one platform.
 *   <li>Conditional GET: send the last ETag; an unchanged board answers 304 with no body.
 *   <li>POST with a JSON body for platforms whose list is a search (Workday, issue #110), with the same rules.
 *   <li>5xx and network errors are retried twice within the tick; 404 and 429 are not.
 *   <li>Bodies over {@value #MAX_BODY_BYTES} bytes are rejected, so a broken endpoint can't exhaust memory.
 *   <li>No cookies, except from {@link #withCookies()}, for sites that expect a session (Eightfold, issue #118).
 *   <li>Every request is counted as {@code earlybird.source.calls}, by platform (the host's last two labels, so
 *       all Workday tenants count as {@code myworkdayjobs.com}) and outcome, so the outbound traffic each platform
 *       costs can be read off {@code /actuator/prometheus}. The body bytes read (after gzip is undone) are counted
 *       as {@code earlybird.source.body.bytes} by platform.
 * </ul>
 */
public final class SourceHttp {

    static final int MAX_PER_HOST = 4;
    static final long MAX_BODY_BYTES = 32L * 1024 * 1024;

    /** Turns a successful response body into a value. The stream is closed by the caller. */
    @FunctionalInterface
    public interface BodyReader<T> {
        T read(InputStream body) throws IOException;
    }

    public sealed interface Result<T> {
        record NotModified<T>() implements Result<T> {}

        record Ok<T>(T body, String etag) implements Result<T> {}
    }

    private final RestClient client;
    private final String userAgent;
    private final Duration connectTimeout;
    private final Duration readTimeout;
    private final List<Duration> retryBackoff;
    private final Map<String, Semaphore> permitsByHost = new ConcurrentHashMap<>();
    private final MeterRegistry meters;

    /** A client whose calls are counted nowhere, for the command-line tools. */
    public SourceHttp(String userAgent) {
        this(userAgent, new CompositeMeterRegistry());
    }

    public SourceHttp(String userAgent, MeterRegistry meters) {
        this(userAgent, Duration.ofSeconds(5), Duration.ofSeconds(20), List.of(Duration.ofSeconds(1), Duration.ofSeconds(3)),
                null, meters);
    }

    SourceHttp(String userAgent, Duration connectTimeout, Duration readTimeout, List<Duration> retryBackoff) {
        this(userAgent, connectTimeout, readTimeout, retryBackoff, null, new CompositeMeterRegistry());
    }

    SourceHttp(String userAgent, Duration connectTimeout, Duration readTimeout, List<Duration> retryBackoff,
            MeterRegistry meters) {
        this(userAgent, connectTimeout, readTimeout, retryBackoff, null, meters);
    }

    private SourceHttp(String userAgent, Duration connectTimeout, Duration readTimeout, List<Duration> retryBackoff,
            CookieHandler cookies, MeterRegistry meters) {
        HttpClient.Builder builder = HttpClient.newBuilder()
                .connectTimeout(connectTimeout)
                .followRedirects(HttpClient.Redirect.NORMAL);
        if (cookies != null) {
            builder.cookieHandler(cookies);
        }
        HttpClient jdk = builder.build();
        var factory = new JdkClientHttpRequestFactory(jdk);
        factory.setReadTimeout(readTimeout);
        factory.enableCompression(true);
        this.client = RestClient.builder()
                .requestFactory(factory)
                .defaultHeader(HttpHeaders.USER_AGENT, userAgent)
                .build();
        this.userAgent = userAgent;
        this.connectTimeout = connectTimeout;
        this.readTimeout = readTimeout;
        this.retryBackoff = List.copyOf(retryBackoff);
        this.meters = meters;
    }

    /**
     * A client like this one that keeps the cookies sites set, in memory, and sends them back to the same site, as a
     * browser would. For career sites that expect a session: Microsoft's answered a first request without its cookie
     * with 429 (issue #118). Its own per-host limits apply, separate from this client's; its calls are counted in
     * the same registry.
     */
    public SourceHttp withCookies() {
        return new SourceHttp(userAgent, connectTimeout, readTimeout, retryBackoff, new CookieManager(null, SAME_SITE),
                meters);
    }

    /**
     * Accepts a cookie for the host that set it or a parent domain of it, as browsers do (RFC 6265). Java's
     * {@code ACCEPT_ORIGINAL_SERVER} follows the older RFC 2965 and turns away {@code Domain=microsoft.com} from
     * {@code apply.careers.microsoft.com}, which is exactly the session cookie Microsoft's API wants. A bare top-level
     * domain ({@code Domain=com}) is never accepted. A host-only cookie on a dotless host such as localhost arrives
     * with the domain {@code localhost.local}, which {@link CookieManager} gives it.
     */
    static final CookiePolicy SAME_SITE = (uri, cookie) -> {
        String host = uri.getHost();
        String domain = cookie.getDomain();
        if (host == null || domain == null) {
            return false;
        }
        String h = host.toLowerCase(Locale.ROOT);
        String d = (domain.startsWith(".") ? domain.substring(1) : domain).toLowerCase(Locale.ROOT);
        return d.equals(h) || d.equals(h + ".local") || (d.indexOf('.') > 0 && h.endsWith("." + d));
    };

    /**
     * {@code EarlyBirdBot/1.0 (+url)} so board operators can see who we are. A localhost base URL tells them
     * nothing, so local runs point at the GitHub repository instead.
     */
    public static String userAgent(String publicBaseUrl) {
        String contact = publicBaseUrl == null || publicBaseUrl.isBlank() || publicBaseUrl.contains("localhost")
                ? "https://github.com/yuvrajtiwary-bitmesraece/earlybird"
                : publicBaseUrl;
        return "EarlyBirdBot/1.0 (+" + contact + ")";
    }

    /**
     * GETs {@code uri}, retrying transient failures.
     *
     * @param etag sent as If-None-Match when not null
     * @throws SourceException when the board can't be read
     */
    public <T> Result<T> get(URI uri, String etag, BodyReader<T> reader) {
        return send(uri, etag, null, reader);
    }

    /**
     * POSTs {@code json} to {@code uri} and reads the answer, retrying transient failures like {@link #get}.
     *
     * @throws SourceException when the board can't be read
     */
    public <T> T post(URI uri, String json, BodyReader<T> reader) {
        return switch (send(uri, null, json, reader)) {
            case Result.Ok<T>(T body, String ignored) -> body;
            case Result.NotModified<T> ignored -> throw new SourceException(Kind.BAD_RESPONSE, 304,
                    "304 to a POST from " + uri.getHost());
        };
    }

    private <T> Result<T> send(URI uri, String etag, String json, BodyReader<T> reader) {
        Semaphore permits = permitsByHost.computeIfAbsent(uri.getHost(), h -> new Semaphore(MAX_PER_HOST, true));
        for (int attempt = 0; ; attempt++) {
            try {
                permits.acquire();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new SourceException(Kind.NETWORK, 0, null, "interrupted", e);
            }
            try {
                return once(uri, etag, json, reader);
            } catch (SourceException e) {
                if (!e.retryable() || attempt >= retryBackoff.size()) {
                    throw e;
                }
            } finally {
                permits.release(); // never hold the host's slot while sleeping
            }
            sleep(retryBackoff.get(attempt));
        }
    }

    /** One request, counted by platform and outcome whatever happens to it. */
    private <T> Result<T> once(URI uri, String etag, String json, BodyReader<T> reader) {
        String outcome = "error";
        try {
            Result<T> result = request(uri, etag, json, reader);
            outcome = result instanceof Result.NotModified<T> ? "not_modified" : "ok";
            return result;
        } catch (SourceException e) {
            outcome = e.kind().name().toLowerCase(Locale.ROOT);
            throw e;
        } finally {
            meters.counter("earlybird.source.calls", "platform", platformOf(uri.getHost()), "outcome", outcome)
                    .increment();
        }
    }

    /**
     * The platform a host belongs to, for counting: its last two labels, lower case ({@code acme.wd5.myworkdayjobs.com}
     * is {@code myworkdayjobs.com}). A dotless host or an IP address counts as itself.
     */
    static String platformOf(String host) {
        if (host == null || host.isBlank()) {
            return "unknown";
        }
        String h = host.toLowerCase(Locale.ROOT);
        if (h.startsWith("[") || h.chars().allMatch(c -> c == '.' || Character.isDigit(c))) {
            return h;
        }
        int last = h.lastIndexOf('.');
        if (last <= 0) {
            return h;
        }
        int previous = h.lastIndexOf('.', last - 1);
        return previous < 0 ? h : h.substring(previous + 1);
    }

    private <T> Result<T> request(URI uri, String etag, String json, BodyReader<T> reader) {
        try {
            RestClient.RequestBodySpec spec = client.method(json == null ? HttpMethod.GET : HttpMethod.POST).uri(uri);
            if (json != null) {
                spec.contentType(MediaType.APPLICATION_JSON).body(json);
            }
            return spec
                    .headers(h -> {
                        h.setAccept(List.of(MediaType.APPLICATION_JSON));
                        if (etag != null && !etag.isBlank()) {
                            h.setIfNoneMatch(etag);
                        }
                    })
                    .exchange((request, response) -> {
                        HttpStatusCode status = response.getStatusCode();
                        if (status.value() == 304) {
                            return new Result.NotModified<T>();
                        }
                        if (status.is2xxSuccessful()) {
                            var body = new LimitedInputStream(response.getBody(), MAX_BODY_BYTES);
                            try (body) {
                                return new Result.Ok<>(reader.read(body), response.getHeaders().getETag());
                            } finally {
                                meters.counter("earlybird.source.body.bytes", "platform", platformOf(uri.getHost()))
                                        .increment(body.count);
                            }
                        }
                        throw failure(status, response.getHeaders(), uri);
                    }, true);
        } catch (SourceException e) {
            throw e;
        } catch (JacksonIOException e) {
            // Issue #213: the connection broke while Jackson read the body. That's the network, not bad JSON, so
            // it's retried; only our own size limit, which Jackson wraps the same way, is the response's fault.
            if (e.getCause() instanceof BodyTooLargeException tooLarge) {
                throw new SourceException(Kind.BAD_RESPONSE, 200, null, tooLarge.getMessage(), tooLarge);
            }
            throw new SourceException(Kind.NETWORK, 0, null, "network error reading " + uri.getHost() + ": "
                    + e.getCause().getClass().getSimpleName(), e);
        } catch (JacksonException e) {
            throw new SourceException(Kind.BAD_RESPONSE, 200, null, "unreadable JSON from " + uri.getHost(), e);
        } catch (ResourceAccessException e) {
            if (e.getCause() instanceof BodyTooLargeException tooLarge) {
                throw new SourceException(Kind.BAD_RESPONSE, 200, null, tooLarge.getMessage(), tooLarge);
            }
            throw new SourceException(Kind.NETWORK, 0, null, "network error calling " + uri.getHost() + ": "
                    + e.getMostSpecificCause().getClass().getSimpleName(), e);
        } catch (RestClientException e) {
            throw new SourceException(Kind.NETWORK, 0, null, "request to " + uri.getHost() + " failed", e);
        }
    }

    private static SourceException failure(HttpStatusCode status, HttpHeaders headers, URI uri) {
        int code = status.value();
        String where = uri.getHost() + uri.getPath();
        if (code == 404) {
            return new SourceException(Kind.NOT_FOUND, code, "404 Not Found: " + where);
        }
        if (code == 429) {
            Duration retryAfter = parseRetryAfter(headers.getFirst(HttpHeaders.RETRY_AFTER));
            return new SourceException(Kind.RATE_LIMITED, code, retryAfter, "429 Too Many Requests: " + where, null);
        }
        if (status.is5xxServerError()) {
            return new SourceException(Kind.SERVER_ERROR, code, code + " from " + where);
        }
        return new SourceException(Kind.HTTP_ERROR, code, code + " from " + where);
    }

    /** Retry-After is either seconds ("120") or an HTTP date. */
    static Duration parseRetryAfter(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return Duration.ofSeconds(Math.max(0, Long.parseLong(value.strip())));
        } catch (NumberFormatException notSeconds) {
            try {
                ZonedDateTime at = ZonedDateTime.parse(value.strip(), DateTimeFormatter.RFC_1123_DATE_TIME);
                Duration d = Duration.between(ZonedDateTime.now(at.getZone()), at);
                return d.isNegative() ? Duration.ZERO : d;
            } catch (RuntimeException unparseable) {
                return null;
            }
        }
    }

    private static void sleep(Duration duration) {
        try {
            Thread.sleep(duration);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new SourceException(Kind.NETWORK, 0, null, "interrupted", e);
        }
    }

    static final class BodyTooLargeException extends IOException {
        BodyTooLargeException(long limit) {
            super("response body larger than " + limit + " bytes");
        }
    }

    /** Fails the read once more than {@code limit} bytes have been consumed. */
    static final class LimitedInputStream extends FilterInputStream {
        private final long limit;
        private long count;

        LimitedInputStream(InputStream in, long limit) {
            super(in);
            this.limit = limit;
        }

        @Override
        public int read() throws IOException {
            int b = super.read();
            if (b >= 0) {
                check(1);
            }
            return b;
        }

        @Override
        public int read(byte[] buffer, int off, int len) throws IOException {
            int n = super.read(buffer, off, len);
            if (n > 0) {
                check(n);
            }
            return n;
        }

        private void check(int n) throws IOException {
            count += n;
            if (count > limit) {
                throw new BodyTooLargeException(limit);
            }
        }
    }
}
