package io.github.yuvrajtiwary.earlybird.sources;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.containing;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.notFound;
import static com.github.tomakehurst.wiremock.client.WireMock.equalToJson;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.serviceUnavailable;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static com.github.tomakehurst.wiremock.stubbing.Scenario.STARTED;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import io.github.yuvrajtiwary.earlybird.sources.SourceException.Kind;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import tools.jackson.core.exc.JacksonIOException;

class SourceHttpTest {

    @RegisterExtension
    static WireMockExtension wm = WireMockExtension.newInstance().options(wireMockConfig().dynamicPort()).build();

    private final SourceHttp http = TestHttp.fast();

    private URI uri(String path) {
        return URI.create(wm.baseUrl() + path);
    }

    private static String asString(InputStream body) throws java.io.IOException {
        return new String(body.readAllBytes(), StandardCharsets.UTF_8);
    }

    private static double calls(SimpleMeterRegistry meters, String platform, String outcome) {
        var counter = meters.find("earlybird.source.calls").tag("platform", platform).tag("outcome", outcome).counter();
        return counter == null ? 0 : counter.count();
    }

    @Test
    void countsEveryAttemptByPlatformAndOutcome() {
        var meters = new SimpleMeterRegistry();
        var counted = new SourceHttp(TestHttp.USER_AGENT, Duration.ofSeconds(2), Duration.ofMillis(800),
                List.of(Duration.ZERO, Duration.ZERO), meters);
        wm.stubFor(get(urlEqualTo("/c/ok")).willReturn(okJson("{}").withHeader("ETag", "\"v1\"")));
        wm.stubFor(get(urlEqualTo("/c/ok")).withHeader("If-None-Match", containing("v1"))
                .willReturn(aResponse().withStatus(304)));
        wm.stubFor(get(urlEqualTo("/c/down")).willReturn(serviceUnavailable()));
        wm.stubFor(get(urlEqualTo("/c/limited")).willReturn(aResponse().withStatus(429)));

        counted.get(uri("/c/ok"), null, SourceHttpTest::asString);
        counted.get(uri("/c/ok"), "\"v1\"", SourceHttpTest::asString);
        assertThatThrownBy(() -> counted.get(uri("/c/down"), null, SourceHttpTest::asString));
        assertThatThrownBy(() -> counted.get(uri("/c/limited"), null, SourceHttpTest::asString));
        assertThatThrownBy(() -> counted.get(uri("/c/ok"), null, body -> {
            throw new IllegalStateException("a reader bug");
        }));
        counted.withCookies().get(uri("/c/ok"), null, SourceHttpTest::asString);

        assertThat(calls(meters, "localhost", "ok")).isEqualTo(2); // the cookie client counts in the same registry
        assertThat(calls(meters, "localhost", "not_modified")).isEqualTo(1);
        assertThat(calls(meters, "localhost", "server_error")).isEqualTo(3); // the first try and both retries
        assertThat(calls(meters, "localhost", "rate_limited")).isEqualTo(1);
        assertThat(calls(meters, "localhost", "error")).isEqualTo(1);
        assertThat(meters.get("earlybird.source.body.bytes").tag("platform", "localhost").counter().count())
                .isEqualTo(4); // "{}" twice; the reader that threw read nothing
    }

    @Test
    void aPlatformIsTheHostsLastTwoLabels() {
        assertThat(SourceHttp.platformOf("acme.wd5.myworkdayjobs.com")).isEqualTo("myworkdayjobs.com");
        assertThat(SourceHttp.platformOf("Boards-API.Greenhouse.io")).isEqualTo("greenhouse.io");
        assertThat(SourceHttp.platformOf("api.lever.co")).isEqualTo("lever.co");
        assertThat(SourceHttp.platformOf("keka.com")).isEqualTo("keka.com");
        assertThat(SourceHttp.platformOf("localhost")).isEqualTo("localhost");
        assertThat(SourceHttp.platformOf("127.0.0.1")).isEqualTo("127.0.0.1");
        assertThat(SourceHttp.platformOf("[::1]")).isEqualTo("[::1]");
        assertThat(SourceHttp.platformOf(null)).isEqualTo("unknown");
    }

    @Test
    void identifiesItselfAndAsksForCompression() {
        wm.stubFor(get(urlEqualTo("/ok")).willReturn(okJson("{}")));

        http.get(uri("/ok"), null, SourceHttpTest::asString);

        wm.verify(getRequestedFor(urlEqualTo("/ok"))
                .withHeader("User-Agent", equalTo(TestHttp.USER_AGENT))
                .withHeader("Accept-Encoding", containing("gzip")));
    }

    @Test
    void readsGzipCompressedResponses() {
        String big = "{\"jobs\": [" + "{\"id\": 1},".repeat(2000) + "{\"id\": 2}]}";
        wm.stubFor(get(urlEqualTo("/big")).willReturn(okJson(big))); // WireMock gzips when the client accepts it

        var result = http.get(uri("/big"), null, SourceHttpTest::asString);

        assertThat(((SourceHttp.Result.Ok<String>) result).body()).isEqualTo(big);
    }

    @Test
    void returnsTheEtagAndHandles304() {
        wm.stubFor(get(urlEqualTo("/etag")).willReturn(okJson("{}").withHeader("ETag", "W/\"abc\"")));
        wm.stubFor(get(urlEqualTo("/etag")).withHeader("If-None-Match", containing("abc"))
                .willReturn(aResponse().withStatus(304)));

        var first = http.get(uri("/etag"), null, SourceHttpTest::asString);
        // Send back exactly what the server gave us. (WireMock's Jetty appends "--gzip" to the ETag of a
        // compressed response and strips it again from If-None-Match, so the stub sees "abc" either way.)
        String etag = ((SourceHttp.Result.Ok<String>) first).etag();
        var second = http.get(uri("/etag"), etag, SourceHttpTest::asString);

        assertThat(etag).startsWith("W/\"abc");
        assertThat(second).isInstanceOf(SourceHttp.Result.NotModified.class);
    }

    @Test
    void retriesServerErrorsThenSucceeds() {
        wm.stubFor(get(urlEqualTo("/flaky")).inScenario("flaky").whenScenarioStateIs(STARTED)
                .willReturn(serviceUnavailable()).willSetStateTo("recovered"));
        wm.stubFor(get(urlEqualTo("/flaky")).inScenario("flaky").whenScenarioStateIs("recovered")
                .willReturn(okJson("{\"ok\": true}")));

        var result = http.get(uri("/flaky"), null, SourceHttpTest::asString);

        assertThat(result).isInstanceOf(SourceHttp.Result.Ok.class);
        wm.verify(2, getRequestedFor(urlEqualTo("/flaky")));
    }

    @Test
    void givesUpAfterTwoRetries() {
        wm.stubFor(get(urlEqualTo("/down")).willReturn(serviceUnavailable()));

        assertThatThrownBy(() -> http.get(uri("/down"), null, SourceHttpTest::asString))
                .isInstanceOfSatisfying(SourceException.class, e -> {
                    assertThat(e.kind()).isEqualTo(Kind.SERVER_ERROR);
                    assertThat(e.status()).isEqualTo(503);
                });
        wm.verify(3, getRequestedFor(urlEqualTo("/down")));
    }

    @Test
    void doesNotRetryNotFound() {
        wm.stubFor(get(urlEqualTo("/missing")).willReturn(notFound()));

        assertThatThrownBy(() -> http.get(uri("/missing"), null, SourceHttpTest::asString))
                .isInstanceOfSatisfying(SourceException.class, e -> assertThat(e.kind()).isEqualTo(Kind.NOT_FOUND));
        wm.verify(1, getRequestedFor(urlEqualTo("/missing")));
    }

    @Test
    void rateLimitingIsNotRetriedAndKeepsRetryAfter() {
        wm.stubFor(get(urlEqualTo("/slow-down"))
                .willReturn(aResponse().withStatus(429).withHeader("Retry-After", "120")));

        assertThatThrownBy(() -> http.get(uri("/slow-down"), null, SourceHttpTest::asString))
                .isInstanceOfSatisfying(SourceException.class, e -> {
                    assertThat(e.kind()).isEqualTo(Kind.RATE_LIMITED);
                    assertThat(e.retryAfter()).isEqualTo(Duration.ofSeconds(120));
                });
        wm.verify(1, getRequestedFor(urlEqualTo("/slow-down")));
    }

    @Test
    void aTimeoutIsANetworkErrorAndIsRetried() {
        wm.stubFor(get(urlEqualTo("/hang")).willReturn(okJson("{}").withFixedDelay(2_000)));

        assertThatThrownBy(() -> http.get(uri("/hang"), null, SourceHttpTest::asString))
                .isInstanceOfSatisfying(SourceException.class, e -> assertThat(e.kind()).isEqualTo(Kind.NETWORK));
        wm.verify(3, getRequestedFor(urlEqualTo("/hang")));
    }

    /**
     * Issue #5: headers arrive at once, then the body stalls. The read timeout must cover the body too, or the
     * board's thread (and the whole tick) waits forever.
     */
    @Test
    void aBodyThatStallsTimesOutLikeAnyOtherRead() {
        String body = "{\"jobs\": [" + "{\"id\": 1},".repeat(200) + "{\"id\": 2}]}";
        wm.stubFor(get(urlEqualTo("/trickle")).willReturn(okJson(body).withChunkedDribbleDelay(20, 30_000)));

        long started = System.nanoTime();
        assertTimeoutPreemptively(Duration.ofSeconds(15), () ->
                assertThatThrownBy(() -> http.get(uri("/trickle"), null, SourceHttpTest::asString))
                        .isInstanceOfSatisfying(SourceException.class, e -> assertThat(e.kind()).isEqualTo(Kind.NETWORK)));
        // Three attempts of 0.8 s each, plus overhead, and far less than the 30 s the body would take.
        assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofSeconds(6));
        wm.verify(3, getRequestedFor(urlEqualTo("/trickle")));
    }

    /**
     * A connection that breaks mid-body while Jackson reads it is a network error, retried, not "unreadable JSON"
     * (checked for issue #201: Spring reports it before Jackson's own exception can reach us).
     */
    @Test
    void aJsonBodyCutOffMidwayIsANetworkErrorAndIsRetried() {
        wm.stubFor(get(urlEqualTo("/trickle-json")).willReturn(aResponse().withStatus(200)
                .withFault(com.github.tomakehurst.wiremock.http.Fault.MALFORMED_RESPONSE_CHUNK)));

        assertTimeoutPreemptively(Duration.ofSeconds(15), () ->
                assertThatThrownBy(() -> http.get(uri("/trickle-json"), null, b -> TestHttp.MAPPER.readTree(b)))
                        .isInstanceOfSatisfying(SourceException.class, e -> {
                            assertThat(e.kind()).isEqualTo(Kind.NETWORK);
                            assertThat(e.getMessage()).doesNotContain("unreadable JSON");
                        }));
        wm.verify(3, getRequestedFor(urlEqualTo("/trickle-json")));
    }

    /**
     * Issue #213, the other timing of the test above: when the break reaches Jackson mid-read, Jackson wraps the
     * IOException. That is still a network error, retried, not "unreadable JSON".
     */
    @Test
    void aConnectionBreakingWhileJacksonReadsIsANetworkErrorAndIsRetried() {
        wm.stubFor(get(urlEqualTo("/broken-read")).willReturn(okJson("{\"jobs\": []}")));

        assertThatThrownBy(() -> http.get(uri("/broken-read"), null, b -> {
            throw JacksonIOException.construct(new java.io.IOException("Connection reset"));
        })).isInstanceOfSatisfying(SourceException.class, e -> {
            assertThat(e.kind()).isEqualTo(Kind.NETWORK);
            assertThat(e.getMessage()).doesNotContain("unreadable JSON");
        });
        wm.verify(3, getRequestedFor(urlEqualTo("/broken-read")));
    }

    /** Our size limit, met while Jackson reads, stays the response's fault: not retried. */
    @Test
    void aBodyOverTheLimitMetWhileJacksonReadsIsABadResponse() {
        wm.stubFor(get(urlEqualTo("/huge")).willReturn(okJson("{\"jobs\": []}")));

        assertThatThrownBy(() -> http.get(uri("/huge"), null, b -> {
            throw JacksonIOException.construct(new SourceHttp.BodyTooLargeException(SourceHttp.MAX_BODY_BYTES));
        })).isInstanceOfSatisfying(SourceException.class, e -> assertThat(e.kind()).isEqualTo(Kind.BAD_RESPONSE));
        wm.verify(1, getRequestedFor(urlEqualTo("/huge")));
    }

    @Test
    void invalidJsonIsABadResponseAndIsNotRetried() {
        wm.stubFor(get(urlEqualTo("/html")).willReturn(aResponse().withStatus(200).withBody("<html>oops</html>")));

        assertThatThrownBy(() -> http.get(uri("/html"), null, body -> TestHttp.MAPPER.readTree(body)))
                .isInstanceOfSatisfying(SourceException.class, e -> assertThat(e.kind()).isEqualTo(Kind.BAD_RESPONSE));
        wm.verify(1, getRequestedFor(urlEqualTo("/html")));
    }

    @Test
    void stopsReadingBodiesOverTheLimit() {
        var in = new SourceHttp.LimitedInputStream(new ByteArrayInputStream(new byte[11]), 10);

        assertThatThrownBy(in::readAllBytes).isInstanceOf(SourceHttp.BodyTooLargeException.class);
    }

    /** Issue #110: Workday's list is a POST with a JSON body, with the GET's retries. */
    @Test
    void postsJsonAndRetriesAServerError() {
        wm.stubFor(post(urlEqualTo("/search")).inScenario("post").whenScenarioStateIs(STARTED)
                .willReturn(serviceUnavailable()).willSetStateTo("recovered"));
        wm.stubFor(post(urlEqualTo("/search")).inScenario("post").whenScenarioStateIs("recovered")
                .withHeader("Content-Type", containing("application/json"))
                .withRequestBody(equalToJson("{\"offset\": 20}"))
                .willReturn(okJson("{\"total\": 1}")));

        String body = TestHttp.fast().post(uri("/search"), "{\"offset\": 20}", SourceHttpTest::asString);

        assertThat(body).isEqualTo("{\"total\": 1}");
        wm.verify(2, postRequestedFor(urlEqualTo("/search")).withHeader("Accept", containing("application/json")));
    }

    @Test
    void aPostThatKeepsFailingThrows() {
        wm.stubFor(post(urlEqualTo("/gone")).willReturn(notFound()));

        assertThatThrownBy(() -> TestHttp.fast().post(uri("/gone"), "{}", SourceHttpTest::asString))
                .isInstanceOfSatisfying(SourceException.class, e -> assertThat(e.kind()).isEqualTo(Kind.NOT_FOUND));
    }

    /** Issue #118: a site that expects a session gets its cookie back; other sites never see one. */
    @Test
    void onlyTheCookieKeepingClientSendsCookiesBack() {
        wm.stubFor(get(urlEqualTo("/first")).willReturn(okJson("{}").withHeader("Set-Cookie", "_vs=abc; Path=/")));
        wm.stubFor(get(urlEqualTo("/second")).willReturn(okJson("{}")));

        SourceHttp session = TestHttp.fast().withCookies();
        session.get(uri("/first"), null, SourceHttpTest::asString);
        session.get(uri("/second"), null, SourceHttpTest::asString);
        wm.verify(getRequestedFor(urlEqualTo("/second")).withHeader("Cookie", containing("_vs=abc")));

        wm.resetRequests();
        http.get(uri("/first"), null, SourceHttpTest::asString);
        http.get(uri("/second"), null, SourceHttpTest::asString);
        wm.verify(getRequestedFor(urlEqualTo("/second")).withoutHeader("Cookie"));
    }

    /** Microsoft's session cookie is set for its parent domain, which Java's own policy turns away (issue #118). */
    @Test
    void aParentDomainsCookieIsKeptAndSentBackToTheSameSite() throws Exception {
        var cookies = new java.net.CookieManager(null, SourceHttp.SAME_SITE);
        URI robots = URI.create("https://apply.careers.microsoft.com/robots.txt");
        cookies.put(robots, java.util.Map.of("Set-Cookie", java.util.List.of(
                "_vs=abc; Domain=microsoft.com; Expires=Thu, 02 Dec 2027 04:03:12 GMT; Secure; HttpOnly; Path=/",
                "_vscid=def; Domain=apply.careers.microsoft.com; Secure; HttpOnly; Path=/",
                "evil=1; Domain=example.com; Path=/",
                "tld=1; Domain=com; Path=/")));

        var sent = cookies.get(URI.create("https://apply.careers.microsoft.com/api/pcsx/search"), java.util.Map.of());

        assertThat(String.join("; ", sent.getOrDefault("Cookie", java.util.List.of())))
                .contains("_vs=abc", "_vscid=def").doesNotContain("evil", "tld");
        assertThat(cookies.get(URI.create("https://example.com/"), java.util.Map.of()).getOrDefault("Cookie",
                java.util.List.of())).isEmpty();
    }

    @Test
    void parsesRetryAfterInEitherFormat() {
        assertThat(SourceHttp.parseRetryAfter("30")).isEqualTo(Duration.ofSeconds(30));
        assertThat(SourceHttp.parseRetryAfter("Wed, 21 Oct 2015 07:28:00 GMT")).isEqualTo(Duration.ZERO); // past
        assertThat(SourceHttp.parseRetryAfter("soon")).isNull();
        assertThat(SourceHttp.parseRetryAfter(null)).isNull();
    }

    @Test
    void userAgentPointsAtTheRepoWhenRunningLocally() {
        assertThat(SourceHttp.userAgent("http://localhost:8080")).isEqualTo(TestHttp.USER_AGENT);
        assertThat(SourceHttp.userAgent("https://earlybird.onrender.com"))
                .isEqualTo("EarlyBirdBot/1.0 (+https://earlybird.onrender.com)");
    }
}
