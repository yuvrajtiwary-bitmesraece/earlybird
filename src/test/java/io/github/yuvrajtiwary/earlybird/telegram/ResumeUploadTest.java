package io.github.yuvrajtiwary.earlybird.telegram;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.github.yuvrajtiwary.earlybird.common.TokenBucketRateLimiter;
import io.github.yuvrajtiwary.earlybird.persistence.Profile;
import io.github.yuvrajtiwary.earlybird.persistence.RoleCategory;
import io.github.yuvrajtiwary.earlybird.persistence.User;
import io.github.yuvrajtiwary.earlybird.profiles.ProfileService;
import io.github.yuvrajtiwary.earlybird.profiles.ResumeAnalyzer;
import io.github.yuvrajtiwary.earlybird.profiles.ResumeAnalyzer.ResumeException;
import io.github.yuvrajtiwary.earlybird.profiles.ResumeAnalyzer.ResumeException.Reason;
import io.github.yuvrajtiwary.earlybird.profiles.ResumeFacts;
import io.github.yuvrajtiwary.earlybird.support.MutableClock;
import io.github.yuvrajtiwary.earlybird.telegram.Session.Draft;
import io.github.yuvrajtiwary.earlybird.telegram.Session.State;
import io.github.yuvrajtiwary.earlybird.telegram.api.Chat;
import io.github.yuvrajtiwary.earlybird.telegram.api.Document;
import io.github.yuvrajtiwary.earlybird.telegram.api.Message;
import io.github.yuvrajtiwary.earlybird.telegram.api.TelegramApi;
import io.github.yuvrajtiwary.earlybird.telegram.api.TelegramException;
import io.github.yuvrajtiwary.earlybird.telegram.api.TgFile;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.Semaphore;
import org.junit.jupiter.api.Test;

/** Issue #56: resumes are read one at a time, so a burst of uploads can't exhaust a 512 MB instance. */
class ResumeUploadTest {

    private static final long CHAT = 77L;
    private final TelegramApi api = mock(TelegramApi.class);
    private final SessionStore sessions = mock(SessionStore.class);
    private final ResumeAnalyzer analyzer = mock(ResumeAnalyzer.class);
    private final ProfileService profiles = mock(ProfileService.class);
    private final ProfileFlows flows = mock(ProfileFlows.class);
    private final User user = new User(5, 77, CHAT, "Asha", null, User.Status.ONBOARDING, null, Instant.EPOCH, null);
    private final Message pdf = new Message(10, null, new Chat(CHAT, "private"), 1L, null,
            new Document("F1", "U1", "resume.pdf", "application/pdf", 2048L));

    private final MutableClock clock = new MutableClock(Instant.parse("2026-12-02T12:00:00Z"));

    private ResumeUpload upload(Semaphore gate) {
        when(sessions.load(5)).thenReturn(new Session(State.ONBOARDING_RESUME, Draft.empty()));
        return new ResumeUpload(api, sessions, profiles, analyzer, flows,
                new Cards("https://eb.test"), new TokenBucketRateLimiter(clock), gate, Duration.ofMillis(20));
    }

    /** A new file arrives and downloads; the notice is message 10. */
    private void aNewResumeArrives() {
        when(api.sendMessage(eq(CHAT), anyString(), isNull())).thenReturn(pdf);
        when(api.getFile("F1")).thenReturn(new TgFile("F1", 2048L, "documents/F1.pdf"));
        when(api.downloadFile("documents/F1.pdf", ResumeUpload.MAX_BYTES)).thenReturn(new byte[] {1, 2, 3});
        when(profiles.find(5)).thenReturn(Optional.of(new Profile(5, List.of(RoleCategory.BACKEND), List.of(), false,
                false, 0, false, List.of(), List.of(), null, 55, 10, null, null, Instant.EPOCH)));
    }

    @Test
    void aResumeArrivingWhileAnotherIsReadIsAskedToComeBack() throws Exception {
        upload(new Semaphore(0)).onDocument(user, pdf); // another resume holds the only turn

        verify(api).sendMessage(CHAT, Texts.resumeBusy(), null);
        verify(api, never()).getFile(anyString());
        verify(analyzer, never()).readText(any());
    }

    @Test
    void theTurnIsGivenBackEvenWhenReadingFails() throws Exception {
        Semaphore gate = new Semaphore(1);
        when(api.sendMessage(eq(CHAT), anyString(), isNull())).thenReturn(pdf);
        when(api.getFile("F1")).thenThrow(new TelegramException(400, "file is gone", null));

        upload(gate).onDocument(user, pdf);

        verify(api).editMessageText(eq(CHAT), anyLong(), eq("I couldn't download that file from Telegram. Please send it again."),
                isNull(), isNull());
        assertThat(gate.availablePermits()).isEqualTo(1);
    }

    /** Issue #183: a failure nobody foresaw still turns the notice into an answer, and the step waits for a file. */
    @Test
    void anUnexpectedFailureStillGetsAnAnswer() throws Exception {
        aNewResumeArrives();
        when(analyzer.readText(any())).thenReturn("Java developer with Spring Boot");
        when(analyzer.parse(anyString())).thenReturn(new ResumeFacts(List.of("Java"), 0.0, 2026, List.of()));
        doThrow(new IllegalStateException("the database is down"))
                .when(profiles).applyResume(eq(5L), any(), anyString());
        Semaphore gate = new Semaphore(1);

        upload(gate).onDocument(user, pdf);

        verify(api).editMessageText(eq(CHAT), eq(10L), eq(Texts.resumeFailed()), isNull(), isNull());
        verify(flows, never()).finish(any(), anyLong(), any());
        verify(sessions, never()).save(anyLong(), any());
        assertThat(gate.availablePermits()).isEqualTo(1);
    }

    /** Issue #131: a person can't spend the day's Gemini budget by sending PDF after PDF. */
    @Test
    void eachPersonGetsThreeNewResumesADay() {
        ResumeUpload upload = upload(new Semaphore(1));

        for (int i = 0; i < 3; i++) {
            assertThat(upload.refusal(5)).as("resume %d", i + 1).isNull();
        }
        assertThat(upload.refusal(5)).startsWith("You've sent a few new resumes today")
                .contains("in about 8 hours");
        assertThat(upload.refusal(6)).as("someone else").isNull();

        clock.advance(Duration.ofHours(8));
        assertThat(upload.refusal(5)).as("a day's third later, one more").isNull();
    }

    @Test
    void everyoneTogetherGetsFortyAtOnceThenAHundredADay() {
        ResumeUpload upload = upload(new Semaphore(1));

        for (long user = 1; user <= 40; user++) {
            assertThat(upload.refusal(user)).isNull();
        }
        assertThat(upload.refusal(41))
                .isEqualTo(Texts.resumeProblem(ResumeException.Reason.AI_BUDGET_USED_UP));
        clock.advance(Duration.ofMinutes(15)); // 100 a day is one every 14.4 minutes
        assertThat(upload.refusal(42)).isNull();
    }

    /**
     * Issue #183: only a resume Gemini read counts. A scanned, locked, broken or stuck PDF, or a day whose AI budget
     * is spent, gives both tokens back; one Gemini failed keeps them, since that call may have been sent.
     */
    @Test
    void onlyAResumeGeminiReadCountsAgainstTheLimits() throws Exception {
        aNewResumeArrives();
        ResumeUpload upload = upload(new Semaphore(1));
        when(analyzer.readText(any()))
                .thenThrow(new ResumeException(Reason.NO_TEXT, "scanned"))
                .thenThrow(new ResumeException(Reason.PASSWORD_PROTECTED, "locked"))
                .thenThrow(new ResumeException(Reason.NOT_A_PDF, "broken"))
                .thenThrow(new ResumeException(Reason.TOO_SLOW, "stuck"))
                .thenReturn("Java developer with Spring Boot");
        when(analyzer.parse(anyString()))
                .thenThrow(new ResumeException(Reason.AI_BUDGET_USED_UP, "used up"))
                .thenThrow(new ResumeException(Reason.AI_BUSY, "503"));

        for (int i = 0; i < 6; i++) {
            upload.onDocument(user, pdf);
        }

        verify(analyzer, times(2)).parse(anyString());
        assertThat(upload.refusal(5)).isNull();
        assertThat(upload.refusal(5)).isNull();
        assertThat(upload.refusal(5)).as("the one Gemini failed counted").startsWith("You've sent a few new resumes");
        for (long other = 100; other < 137; other++) { // 40 - the AI_BUSY one - the two above
            assertThat(upload.refusal(other)).isNull();
        }
        assertThat(upload.refusal(200)).isEqualTo(Texts.resumeProblem(Reason.AI_BUDGET_USED_UP));
    }

    /** Issue #183: when everyone's limit says no, the person's own three stay. */
    @Test
    void everyonesLimitDoesNotUseUpYourOwn() {
        ResumeUpload upload = upload(new Semaphore(1));
        for (long other = 100; other < 140; other++) {
            assertThat(upload.refusal(other)).isNull();
        }
        for (int i = 0; i < 3; i++) {
            assertThat(upload.refusal(5)).isEqualTo(Texts.resumeProblem(Reason.AI_BUDGET_USED_UP));
        }

        clock.advance(Duration.ofHours(1)); // about 4 more for everyone; a person's own takes 8 hours to come back
        for (int i = 0; i < 3; i++) {
            assertThat(upload.refusal(5)).as("resume %d", i + 1).isNull();
        }
    }
}
