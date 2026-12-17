package io.github.yuvrajtiwary.earlybird.telegram;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.matchingJsonPath;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathMatching;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.verification.LoggedRequest;
import io.github.yuvrajtiwary.earlybird.enrich.GeminiClient;
import io.github.yuvrajtiwary.earlybird.persistence.BotSessionRepository;
import io.github.yuvrajtiwary.earlybird.persistence.Profile;
import io.github.yuvrajtiwary.earlybird.persistence.ProfileRepository;
import io.github.yuvrajtiwary.earlybird.persistence.RoleCategory;
import io.github.yuvrajtiwary.earlybird.persistence.User;
import io.github.yuvrajtiwary.earlybird.persistence.UserRepository;
import io.github.yuvrajtiwary.earlybird.support.Fixtures;
import io.github.yuvrajtiwary.earlybird.support.IntegrationTest;
import io.github.yuvrajtiwary.earlybird.support.TestPdfs;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.test.util.ReflectionTestUtils;

/**
 * The bot end to end, driven exactly as Telegram drives it in production: updates POSTed to the webhook.
 * Telegram and Gemini are WireMock; the database is real. Each test uses its own Telegram user.
 */
@IntegrationTest
class BotIT {

    private static final String SECRET = "it-webhook-secret-0123456789abcdefghijklmnop";
    private static final AtomicLong IDS = new AtomicLong(7_000_000);
    private static final String GEMINI = "/v1beta/models/.*:generateContent";

    @Autowired WireMockServer fake;
    @Autowired UserRepository users;
    @Autowired ProfileRepository profiles;
    @Autowired BotSessionRepository sessions;
    @Autowired GeminiClient gemini;
    @Value("${local.server.port}") int port;

    private final long telegramUserId = IDS.incrementAndGet();

    @BeforeEach
    void stubTelegramAndGemini() {
        fake.stubFor(post(urlPathMatching("/bot[^/]+/sendMessage")).willReturn(okJson(
                "{\"ok\": true, \"result\": {\"message_id\": 500, \"date\": 1, \"chat\": {\"id\": 1, \"type\": \"private\"}}}")));
        fake.stubFor(post(urlPathMatching("/bot[^/]+/(editMessageText|editMessageReplyMarkup|answerCallbackQuery"
                + "|setWebhook|setMyCommands|setMyDescription|setMyShortDescription)"))
                .willReturn(okJson("{\"ok\": true, \"result\": true}")));
        fake.stubFor(post(urlPathMatching("/bot[^/]+/(getMyDescription|getMyShortDescription)"))
                .willReturn(okJson("{\"ok\": true, \"result\": {\"description\": \"\", \"short_description\": \"\"}}")));
        fake.stubFor(post(urlPathMatching(GEMINI)).willReturn(okJson(Fixtures.read("gemini/resume-response.json"))));
    }

    /**
     * Every integration test shares this client. One that ran before may have failed a Gemini call, which pauses the
     * client for minutes: resumes sent here would then be refused unsent, and these tests would time out.
     */
    @BeforeEach
    void endAnyGeminiPause() {
        ReflectionTestUtils.setField(gemini, "pausedUntil", Instant.MIN);
        ReflectionTestUtils.setField(gemini, "strikes", 0);
    }

    // ------------------------------------------------------------------------------------------ tests

    @Test
    void aNewUserOnboardsUploadsAResumeAndAlertsTurnOn() {
        String fileId = "F" + telegramUserId;
        stubResumeFile(fileId);

        send(message("/start"));
        send(tap("go:setup"));
        send(tap("r:backend"));
        send(tap("r:fullstack"));
        send(tap("r:done"));
        send(tap("l:blr"));
        send(tap("l:rin"));
        send(tap("l:done"));
        send(tap("x:0"));
        send(tap("i:y"));
        send(document(fileId));

        User user = awaitStatus(User.Status.ACTIVE);
        Profile p = profiles.findByUserId(user.id()).orElseThrow();
        assertThat(p.roles()).containsExactly(RoleCategory.BACKEND, RoleCategory.FULLSTACK);
        assertThat(p.cities()).containsExactly("Bengaluru");
        assertThat(p.remoteIndia()).isTrue();
        assertThat(p.remoteWorldwide()).isFalse();
        assertThat(p.yearsExperience()).isZero();
        assertThat(p.includeInternships()).isTrue();
        assertThat(p.skills()).contains("Spring Boot", "Kubernetes", "JavaScript").doesNotContain("springboot", "k8s");
        assertThat(p.graduationYear()).isEqualTo(2025);
        assertThat(p.resumeSha256()).hasSize(64);
        assertThat(user.consentAt()).isNotNull();
        assertThat(messagesTo(telegramUserId)).anyMatch(m -> m.contains("Alerts are on"));

        // Issue #45: /start sends only the welcome card, with one button. Each step is an edit of that message with
        // its own header card (issue #20), and from step 2 on it shows the answers so far and « Back.
        String cards = "https://earlybird.test/cards/";
        assertThat(messagesTo(telegramUserId))
                .anySatisfy(m -> assertThat(m).contains("Welcome to EarlyBird", cards + "welcome.png?v=", "go:setup"))
                .noneMatch(m -> m.contains("step 1 of 5") || m.contains("Resume read"));
        await().untilAsserted(() -> assertThat(editsIn(telegramUserId))
                .anySatisfy(e -> assertThat(e).contains("step 1 of 5", cards + "step-1-roles.png?v=",
                        "\"show_above_text\":true"))
                .anySatisfy(e -> assertThat(e).contains("step 2 of 5", "Roles: Backend, Full-stack", Keyboards.BACK))
                .anySatisfy(e -> assertThat(e).contains("step 5 of 5", cards + "step-5-resume.png?v=", "cv:skip"))
                // After the PDF, step 5 keeps its header but loses the buttons, which would only be out of date.
                .anySatisfy(e -> assertThat(e).contains("step 5 of 5", "Sent", "\"is_disabled\":true")
                        .doesNotContain("cv:skip"))
                // The reading notice turns into the result; during setup it has no card, as all-set follows at once.
                .anySatisfy(e -> assertThat(e).contains("Resume read", "\"is_disabled\":true"))
                // All-set, sent below the result, then says whether open jobs that already match are coming.
                .anySatisfy(e -> assertThat(e).contains("Alerts are on", cards + "all-set.png?v=")
                        .containsAnyOf("already match", "Nothing open matches")));
        assertThat(messagesTo(telegramUserId))
                .anySatisfy(m -> assertThat(m).contains("Alerts are on", cards + "all-set.png?v="));
    }

    @Test
    void contactDetailsInTheResumeNeverReachGemini() {
        String fileId = "F" + telegramUserId;
        stubResumeFile(fileId);
        onboardWithoutResume();
        send(message("/upload"));
        send(document(fileId));

        await().untilAsserted(() -> assertThat(profileOf().skills()).contains("Spring Boot"));
        List<String> geminiBodies = fake.findAll(postRequestedFor(urlPathMatching(GEMINI))).stream()
                .map(LoggedRequest::getBodyAsString).toList();
        assertThat(geminiBodies).isNotEmpty().allSatisfy(body -> assertThat(body)
                .doesNotContain("asha.kumari@example.com", "98765", "Asha Kumari", "linkedin.com", "560001"));
    }

    @Test
    void theSameUpdateDeliveredTwiceIsHandledOnce() {
        String start = message("/start");
        send(start);
        send(start); // Telegram re-delivers webhook updates it isn't sure we got

        await().during(Duration.ofMillis(700)).atMost(Duration.ofSeconds(10))
                .until(() -> messagesTo(telegramUserId).stream().filter(m -> m.contains("Welcome to EarlyBird")).count() == 1);
    }

    @Test
    void requestsWithoutTheRightSecretAreRejected() throws Exception {
        assertThat(postToWebhook(message("/start"), "wrong-secret")).isEqualTo(401);
        assertThat(postToWebhook(message("/start"), null)).isEqualTo(401);
        assertThat(users.findByTelegramUserId(telegramUserId)).isEmpty();
    }

    @Test
    void groupChatsAreIgnored() {
        send(message("/start").replace("\"type\": \"private\"", "\"type\": \"group\""));

        await().during(Duration.ofMillis(500)).atMost(Duration.ofSeconds(5))
                .until(() -> users.findByTelegramUserId(telegramUserId).isEmpty());
    }

    @Test
    void skillsCanBeAddedAndRemoved() {
        onboardWithoutResume();

        send(message("/skills add k8s, springboot"));
        await().untilAsserted(() -> assertThat(profileOf().skills()).containsExactly("Kubernetes", "Spring Boot"));

        send(message("/skills remove kubernetes"));
        await().untilAsserted(() -> assertThat(profileOf().skills()).containsExactly("Spring Boot"));
    }

    @Test
    void preferencesCanBeChanged() {
        onboardWithoutResume();

        send(message("/prefs"));
        send(tap("p:score"));
        send(tap("s:70"));
        send(tap("p:locs"));
        send(tap("l:pune"));
        send(tap("l:done"));
        send(tap("p:exp"));
        send(tap("px:1.5"));
        send(tap("p:intern"));
        send(tap("pi:y"));

        await().untilAsserted(() -> {
            Profile p = profileOf();
            assertThat(p.minScore()).isEqualTo(70);
            assertThat(p.cities()).containsExactlyInAnyOrder("Bengaluru", "Pune");
            assertThat(p.yearsExperience()).isEqualTo(1.5);
            assertThat(p.includeInternships()).isTrue();
        });
    }

    @Test
    void pauseAndUnpause() {
        onboardWithoutResume();

        send(message("/pause"));
        awaitStatus(User.Status.PAUSED);
        send(message("/unpause"));
        awaitStatus(User.Status.ACTIVE);
    }

    @Test
    void deleteErasesEverything() {
        onboardWithoutResume();
        long userId = users.findByTelegramUserId(telegramUserId).orElseThrow().id();

        send(message("/delete"));
        send(tap("del:yes"));

        await().untilAsserted(() -> assertThat(users.findByTelegramUserId(telegramUserId)).isEmpty());
        assertThat(profiles.findByUserId(userId)).isEmpty();
        assertThat(sessions.find(userId)).isEmpty();
        // The confirmation replaces the "are you sure?" message (an edit, not a new message).
        await().untilAsserted(() -> assertThat(editsIn(telegramUserId)).anyMatch(m -> m.contains("has been deleted")));
    }

    /** Issue #45: skipping the resume turns the setup message itself into "all set": one message, start to end. */
    @Test
    void skippingTheResumeTurnsTheSetupMessageIntoAllSet() {
        onboardWithoutResume();

        await().untilAsserted(() -> assertThat(editsIn(telegramUserId))
                .anySatisfy(e -> assertThat(e).contains("Alerts are on", "all-set.png").doesNotContain("cv:skip"))
                .anySatisfy(e -> assertThat(e).contains("Alerts are on").containsAnyOf("already match", "Nothing open")));
        assertThat(messagesTo(telegramUserId))
                .noneMatch(m -> m.contains("all-set.png") || m.contains("step 1 of 5") || m.contains("step 5 of 5"))
                .filteredOn(m -> m.contains("Welcome to EarlyBird")).hasSize(1);
    }

    /** Issue #45: « Back shows the previous step with its answer still picked, and a changed answer is kept. */
    @Test
    void backReturnsToThePreviousStepWithItsAnswerStillPicked() {
        send(message("/start"));
        send(tap("go:setup"));
        send(tap("r:backend"));
        send(tap("r:done"));
        send(tap(Keyboards.BACK));

        await().untilAsserted(() -> assertThat(editsIn(telegramUserId)).filteredOn(e -> e.contains("step 1 of 5"))
                .hasSize(2).last().satisfies(e -> assertThat(e).containsAnyOf("✓ Backend", "\\u2713 Backend")));

        send(tap("r:mobile"));
        send(tap("r:done"));
        send(tap("l:pune"));
        send(tap("l:done"));
        send(tap("x:0.5"));
        send(tap(Keyboards.BACK)); // from step 4 back to step 3
        send(tap("x:1.5"));
        send(tap("i:n"));
        send(tap("cv:skip"));

        awaitStatus(User.Status.ACTIVE);
        Profile p = profileOf();
        assertThat(p.roles()).containsExactly(RoleCategory.BACKEND, RoleCategory.MOBILE);
        assertThat(p.yearsExperience()).isEqualTo(1.5);
    }

    @Test
    void anOldButtonIsAnsweredButChangesNothing() {
        onboardWithoutResume();

        send(tap("r:backend")); // from the onboarding message, long finished
        send(tap("x:2.5")); // issue #183: these two used to change the profile, as /prefs sent the same data
        send(tap("i:y"));
        send(message("/prefs"));
        send(tap("p:score"));
        send(tap("s:70")); // a user's updates are handled in order, so this one comes after the old taps

        await().untilAsserted(() -> assertThat(profileOf().minScore()).isEqualTo(70));
        fake.verify(postRequestedFor(urlPathMatching("/bot[^/]+/answerCallbackQuery"))
                .withRequestBody(matchingJsonPath("$.text", equalTo(ProfileFlows.STALE))));
        Profile p = profileOf();
        assertThat(p.roles()).containsExactly(RoleCategory.BACKEND);
        assertThat(p.yearsExperience()).isZero();
        assertThat(p.includeInternships()).isFalse();
    }

    // ------------------------------------------------------------------------------------------ helpers

    private void onboardWithoutResume() {
        send(message("/start"));
        send(tap("go:setup"));
        send(tap("r:backend"));
        send(tap("r:done"));
        send(tap("l:blr"));
        send(tap("l:done"));
        send(tap("x:0"));
        send(tap("i:n"));
        send(tap("cv:skip"));
        awaitStatus(User.Status.ACTIVE);
    }

    private User awaitStatus(User.Status status) {
        return await().atMost(Duration.ofSeconds(20)).until(
                () -> users.findByTelegramUserId(telegramUserId).orElse(null),
                u -> u != null && u.status() == status);
    }

    private Profile profileOf() {
        long userId = users.findByTelegramUserId(telegramUserId).orElseThrow().id();
        return profiles.findByUserId(userId).orElseThrow();
    }

    private void stubResumeFile(String fileId) {
        fake.stubFor(post(urlPathMatching("/bot[^/]+/getFile"))
                .withRequestBody(matchingJsonPath("$.file_id", equalTo(fileId)))
                .willReturn(okJson("{\"ok\": true, \"result\": {\"file_id\": \"" + fileId
                        + "\", \"file_path\": \"documents/" + fileId + ".pdf\"}}")));
        fake.stubFor(get(urlPathMatching("/file/bot[^/]+/documents/" + fileId + "\\.pdf"))
                .willReturn(aResponse().withBody(TestPdfs.withLines(TestPdfs.FAKE_RESUME))));
    }

    /** Bodies of all sendMessage calls to this chat. */
    private List<String> messagesTo(long chatId) {
        return callsTo("sendMessage", chatId);
    }

    /** Bodies of all editMessageText calls in this chat. */
    private List<String> editsIn(long chatId) {
        return callsTo("editMessageText", chatId);
    }

    private List<String> callsTo(String method, long chatId) {
        return fake.findAll(postRequestedFor(urlPathMatching("/bot[^/]+/" + method))
                        .withRequestBody(matchingJsonPath("$.chat_id", equalTo(String.valueOf(chatId)))))
                .stream().map(LoggedRequest::getBodyAsString).toList();
    }

    private String from() {
        return "{\"id\": " + telegramUserId + ", \"is_bot\": false, \"first_name\": \"Test\", \"username\": \"tester\"}";
    }

    private String chat() {
        return "{\"id\": " + telegramUserId + ", \"type\": \"private\"}";
    }

    private String message(String text) {
        return "{\"update_id\": " + IDS.incrementAndGet() + ", \"message\": {\"message_id\": " + IDS.incrementAndGet()
                + ", \"date\": 1, \"text\": \"" + text + "\", \"from\": " + from() + ", \"chat\": " + chat() + "}}";
    }

    private String tap(String data) {
        return "{\"update_id\": " + IDS.incrementAndGet() + ", \"callback_query\": {\"id\": \"cb" + IDS.incrementAndGet()
                + "\", \"data\": \"" + data + "\", \"from\": " + from() + ", \"message\": {\"message_id\": 99, "
                + "\"date\": 1, \"chat\": " + chat() + "}}}";
    }

    private String document(String fileId) {
        return "{\"update_id\": " + IDS.incrementAndGet() + ", \"message\": {\"message_id\": " + IDS.incrementAndGet()
                + ", \"date\": 1, \"from\": " + from() + ", \"chat\": " + chat() + ", \"document\": {\"file_id\": \""
                + fileId + "\", \"file_unique_id\": \"U" + fileId + "\", \"file_name\": \"resume.pdf\", "
                + "\"mime_type\": \"application/pdf\", \"file_size\": 2048}}}";
    }

    private void send(String updateJson) {
        try {
            assertThat(postToWebhook(updateJson, SECRET)).isEqualTo(200);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private int postToWebhook(String updateJson, String secret) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + WebhookController.PATH))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(updateJson));
        if (secret != null) {
            request.header(WebhookController.SECRET_HEADER, secret);
        }
        try (HttpClient http = HttpClient.newHttpClient()) {
            return http.send(request.build(), HttpResponse.BodyHandlers.discarding()).statusCode();
        }
    }
}
