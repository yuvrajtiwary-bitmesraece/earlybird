package io.github.yuvrajtiwary.earlybird.enrich;

import io.github.yuvrajtiwary.earlybird.enrich.GeminiException.Kind;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.net.URI;
import java.net.http.HttpClient;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ThreadLocalRandom;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.util.UriComponentsBuilder;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * Gemini's REST API ({@code models/{model}:generateContent}) with schema-constrained JSON output.
 *
 * <p>Plain REST instead of Google's Java SDK: the SDK brings Jackson 2 and its own HTTP stack next to
 * Spring Boot 4's Jackson 3, and a plain HTTP API is easy to fake in tests. The key travels in the
 * {@code x-goog-api-key} header, never in the URL, so it can't end up in logs.
 *
 * <p>Every attempt is counted against {@link GeminiBudget} first. 429 and 5xx are retried with backoff and
 * jitter, at most {@value #MAX_ATTEMPTS} attempts in total, waiting as long as Google's RetryInfo asks (up to
 * a cap). Temperature 0: the same input should give the same tags.
 *
 * <p>Careful with the budget (issue #131), since every attempt spends it:
 * <ul>
 *   <li>Calls start at least {@link #MIN_GAP} apart, inside the free tier's 15 a minute, so a burst (the nightly
 *       catch-up draining its backlog) doesn't earn 429s whose retries cost calls too.
 *   <li>A call that fails on every attempt pauses Gemini for {@link #PAUSE}, doubling while calls keep failing, up
 *       to {@link #MAX_PAUSE}; an answered call ends it. During the pause calls fail at once, unsent and uncounted.
 *       Without it, an evening of Gemini 503s cost three calls a tick for nothing.
 *   <li>A 429 that says Google's daily quota is used up stops all calls until the quota resets: retrying it all
 *       day would only spend our own count.
 * </ul>
 */
public class GeminiClient {

    static final int MAX_ATTEMPTS = 3;
    /** The least time between two calls: the free tier allows 15 a minute. */
    static final Duration MIN_GAP = Duration.ofSeconds(4);
    static final Duration PAUSE = Duration.ofMinutes(2);
    static final Duration MAX_PAUSE = Duration.ofMinutes(30);

    /** One structured-output request. {@code responseSchema} uses Gemini's OpenAPI-style schema. */
    public record Request(String purpose, String systemInstruction, String userText, Map<String, Object> responseSchema) {}

    private final RestClient http;
    private final ObjectMapper mapper;
    private final GeminiBudget budget;
    private final MeterRegistry meters;
    private final URI baseUrl;
    private final String apiKey;
    private final String model;
    private final List<Duration> backoff;
    private final Duration maxRetryWait;
    private final Clock clock;
    private final Duration minGap;
    /** Guards the fields below, which every purpose shares. */
    private final Object gate = new Object();
    /** System.nanoTime() of the next free slot. */
    private long nextSlot = Long.MIN_VALUE;
    private Instant pausedUntil = Instant.MIN;
    private boolean quotaGone;
    /** Calls in a row that failed on every attempt. */
    private int strikes;

    public GeminiClient(ObjectMapper mapper, GeminiBudget budget, MeterRegistry meters, URI baseUrl, String apiKey,
            String model) {
        this(mapper, budget, meters, baseUrl, apiKey, model,
                List.of(Duration.ofSeconds(2), Duration.ofSeconds(5)), Duration.ofSeconds(20), Duration.ofSeconds(60),
                Clock.systemUTC(), MIN_GAP);
    }

    /** Tests: no gap between calls. */
    GeminiClient(ObjectMapper mapper, GeminiBudget budget, MeterRegistry meters, URI baseUrl, String apiKey,
            String model, List<Duration> backoff, Duration maxRetryWait, Duration readTimeout) {
        this(mapper, budget, meters, baseUrl, apiKey, model, backoff, maxRetryWait, readTimeout, Clock.systemUTC(),
                Duration.ZERO);
    }

    GeminiClient(ObjectMapper mapper, GeminiBudget budget, MeterRegistry meters, URI baseUrl, String apiKey,
            String model, List<Duration> backoff, Duration maxRetryWait, Duration readTimeout, Clock clock,
            Duration minGap) {
        this.clock = clock;
        this.minGap = minGap;
        var factory = new JdkClientHttpRequestFactory(
                HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build());
        factory.setReadTimeout(readTimeout);
        factory.enableCompression(true);
        this.http = RestClient.builder().requestFactory(factory).build();
        this.mapper = mapper;
        this.budget = budget;
        this.meters = meters;
        this.baseUrl = baseUrl;
        this.apiKey = apiKey;
        this.model = model;
        this.backoff = List.copyOf(backoff);
        this.maxRetryWait = maxRetryWait;
    }

    public String model() {
        return model;
    }

    /** Sends the request and returns the model's JSON answer. */
    public JsonNode generateJson(Request request) {
        String body = mapper.writeValueAsString(Map.of(
                "systemInstruction", Map.of("parts", List.of(Map.of("text", request.systemInstruction()))),
                "contents", List.of(Map.of("role", "user", "parts", List.of(Map.of("text", request.userText())))),
                "generationConfig", Map.of(
                        "temperature", 0,
                        "responseMimeType", "application/json",
                        "responseSchema", request.responseSchema())));
        URI uri = UriComponentsBuilder.fromUri(baseUrl)
                .path("/v1beta/models/{model}:generateContent")
                .buildAndExpand(model)
                .encode()
                .toUri();

        GeminiException last = null;
        for (int attempt = 1; attempt <= MAX_ATTEMPTS; attempt++) {
            refuseWhilePaused(request.purpose());
            if (!budget.tryConsume()) {
                record(request.purpose(), "budget_exhausted");
                throw new GeminiException(Kind.BUDGET_EXHAUSTED, "daily Gemini budget used up");
            }
            waitForSlot();
            Timer.Sample timer = Timer.start(meters);
            try {
                JsonNode answer = once(uri, body);
                timer.stop(meters.timer("earlybird.gemini", "purpose", request.purpose()));
                record(request.purpose(), "ok");
                synchronized (gate) {
                    strikes = 0;
                    quotaGone = false;
                }
                return answer;
            } catch (RetryableFailure e) {
                timer.stop(meters.timer("earlybird.gemini", "purpose", request.purpose()));
                last = new GeminiException(Kind.UNAVAILABLE, e.getMessage());
                if (attempt < MAX_ATTEMPTS) {
                    sleep(waitBefore(attempt, e.retryAfter));
                }
            } catch (GeminiException e) {
                timer.stop(meters.timer("earlybird.gemini", "purpose", request.purpose()));
                if (e.kind() == Kind.BUDGET_EXHAUSTED) {
                    synchronized (gate) { // Google's own daily quota: nothing gets through until it resets
                        quotaGone = true;
                        pausedUntil = budget.nextReset();
                    }
                }
                record(request.purpose(), e.kind().name().toLowerCase());
                if (e.kind() == Kind.REJECTED) {
                    // Issue #188: a bad key or a retired model rejects every call alike, and each one is paid for.
                    // Pause as after repeated failures, so a misconfiguration can't spend the day's budget.
                    pauseAfterFailure();
                }
                throw e;
            }
        }
        record(request.purpose(), "unavailable");
        pauseAfterFailure();
        throw last;
    }

    /** During a pause a call fails at once: not sent, and not counted against the budget. */
    private void refuseWhilePaused(String purpose) {
        synchronized (gate) {
            if (clock.instant().isBefore(pausedUntil)) {
                record(purpose, "paused");
                throw quotaGone
                        ? new GeminiException(Kind.BUDGET_EXHAUSTED, "Google's daily Gemini quota is used up; not sent")
                        : new GeminiException(Kind.UNAVAILABLE, "Gemini kept failing, pausing until " + pausedUntil
                                + "; not sent");
            }
        }
    }

    /** Starts or lengthens the pause: {@link #PAUSE}, doubled for each failed call in a row, at most {@link #MAX_PAUSE}. */
    private void pauseAfterFailure() {
        synchronized (gate) {
            Duration pause = PAUSE.multipliedBy(1L << Math.min(strikes, 4));
            if (pause.compareTo(MAX_PAUSE) > 0) {
                pause = MAX_PAUSE;
            }
            strikes++;
            quotaGone = false;
            Instant until = clock.instant().plus(pause);
            if (until.isAfter(pausedUntil)) {
                pausedUntil = until;
            }
        }
    }

    /** Waits until at least {@link #MIN_GAP} has passed since the last call started. */
    private void waitForSlot() {
        long wait;
        synchronized (gate) {
            long now = System.nanoTime();
            long slot = nextSlot == Long.MIN_VALUE || nextSlot - now < 0 ? now : nextSlot;
            nextSlot = slot + minGap.toNanos();
            wait = slot - now;
        }
        if (wait > 0) {
            sleep(Duration.ofNanos(wait));
        }
    }

    private JsonNode once(URI uri, String body) {
        try {
            return http.post()
                    .uri(uri)
                    .contentType(MediaType.APPLICATION_JSON)
                    .header("x-goog-api-key", apiKey)
                    .body(body)
                    .exchange((request, response) -> {
                        int status = response.getStatusCode().value();
                        if (status == 200) {
                            return answerOf(mapper.readTree(response.getBody()));
                        }
                        // Error bodies are usually Google's JSON, but a proxy's 502 can be an HTML page.
                        JsonNode error = lenientJson(response.getBody().readAllBytes());
                        String detail = error.path("error").path("message").asString("");
                        String message = "Gemini " + status + " " + error.path("error").path("status").asString("")
                                + (detail.isEmpty() ? "" : ": " + detail.substring(0, Math.min(200, detail.length())));
                        if (status == 429 && dailyQuotaUsedUp(error)) {
                            throw new GeminiException(Kind.BUDGET_EXHAUSTED, message);
                        }
                        if (status == 429 || status >= 500) {
                            throw new RetryableFailure(message, retryDelay(error));
                        }
                        throw new GeminiException(Kind.REJECTED, message);
                    }, true);
        } catch (RetryableFailure | GeminiException e) {
            throw e;
        } catch (JacksonException e) {
            throw new GeminiException(Kind.BAD_OUTPUT, "unreadable response from Gemini", e);
        } catch (RestClientException e) {
            // Timeouts and connection errors. The message is ours: the exception's own text includes the URL.
            throw new RetryableFailure("network error calling Gemini: "
                    + e.getMostSpecificCause().getClass().getSimpleName(), null);
        }
    }

    /** The JSON the model produced, from candidates[0].content.parts[0].text. */
    private JsonNode answerOf(JsonNode response) {
        JsonNode candidate = response.path("candidates").path(0);
        String finish = candidate.path("finishReason").asString("");
        if (!"STOP".equals(finish)) {
            throw new GeminiException(Kind.BAD_OUTPUT, "Gemini stopped with finishReason=" + finish);
        }
        String text = candidate.path("content").path("parts").path(0).path("text").asString("");
        try {
            JsonNode answer = mapper.readTree(text);
            if (!answer.isObject()) {
                throw new GeminiException(Kind.BAD_OUTPUT, "Gemini answer is not a JSON object");
            }
            return answer;
        } catch (JacksonException e) {
            throw new GeminiException(Kind.BAD_OUTPUT, "Gemini answer is not valid JSON", e);
        }
    }

    private JsonNode lenientJson(byte[] body) {
        try {
            return mapper.readTree(body);
        } catch (JacksonException notJson) {
            return mapper.createObjectNode();
        }
    }

    /**
     * Whether a 429 is about the day's quota, not the minute's: a QuotaFailure detail whose violated quota is a
     * per-day one, e.g. {@code GenerateRequestsPerDayPerProjectPerModel-FreeTier}. Waiting minutes won't help that.
     */
    static boolean dailyQuotaUsedUp(JsonNode error) {
        for (JsonNode detail : error.path("error").path("details")) {
            if (detail.path("@type").asString("").endsWith("google.rpc.QuotaFailure")) {
                for (JsonNode violation : detail.path("violations")) {
                    if (violation.path("quotaId").asString("").contains("PerDay")) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    /** Google's RetryInfo detail, e.g. {"@type": ".../google.rpc.RetryInfo", "retryDelay": "12s"}. */
    private static Duration retryDelay(JsonNode error) {
        for (JsonNode detail : error.path("error").path("details")) {
            if (detail.path("@type").asString("").endsWith("google.rpc.RetryInfo")) {
                String delay = detail.path("retryDelay").asString("");
                if (delay.endsWith("s")) {
                    try {
                        return Duration.ofMillis((long) (Double.parseDouble(delay.substring(0, delay.length() - 1)) * 1000));
                    } catch (NumberFormatException ignored) {
                        return null;
                    }
                }
            }
        }
        return null;
    }

    private Duration waitBefore(int attempt, Duration retryAfter) {
        Duration base = retryAfter != null ? retryAfter : backoff.get(Math.min(attempt - 1, backoff.size() - 1));
        long jitter = base.isZero() ? 0 : ThreadLocalRandom.current().nextLong(base.toMillis() / 4 + 1);
        Duration wait = base.plusMillis(jitter);
        return wait.compareTo(maxRetryWait) > 0 ? maxRetryWait : wait;
    }

    private void record(String purpose, String result) {
        meters.counter("earlybird.gemini.calls", "purpose", purpose, "result", result).increment();
    }

    private static void sleep(Duration duration) {
        try {
            Thread.sleep(duration);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new GeminiException(Kind.UNAVAILABLE, "interrupted");
        }
    }

    /** Internal: a failure worth retrying. */
    private static final class RetryableFailure extends RuntimeException {
        private final Duration retryAfter;

        RetryableFailure(String message, Duration retryAfter) {
            super(message, null, false, false);
            this.retryAfter = retryAfter;
        }
    }
}
