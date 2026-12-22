package io.github.yuvrajtiwary.earlybird.alerts;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.github.yuvrajtiwary.earlybird.common.Ids;
import io.github.yuvrajtiwary.earlybird.common.RateLimiter;
import io.github.yuvrajtiwary.earlybird.persistence.AlertRepository;
import io.github.yuvrajtiwary.earlybird.persistence.AlertRepository.DigestItem;
import io.github.yuvrajtiwary.earlybird.persistence.AlertRepository.EveningRecipient;
import io.github.yuvrajtiwary.earlybird.persistence.User;
import io.github.yuvrajtiwary.earlybird.persistence.UserRepository;
import io.github.yuvrajtiwary.earlybird.telegram.api.TelegramApi;
import io.github.yuvrajtiwary.earlybird.telegram.api.TelegramException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.dao.DataAccessResourceFailureException;

/** The 20:00 run (spec 3.10), with the database and Telegram faked and retries that don't sleep. */
class DigestServiceTest {

    private static final Instant NOW = Instant.parse("2026-12-22T14:30:00Z"); // 20:00 IST
    private static final LocalDate TODAY = LocalDate.of(2026, 12, 22);

    private final AlertRepository alerts = mock(AlertRepository.class);
    private final UserRepository users = mock(UserRepository.class);
    private final TelegramApi telegram = mock(TelegramApi.class);
    private final List<Duration> waits = new ArrayList<>();
    private final DigestService digest = new DigestService(alerts, users, telegram, mock(RateLimiter.class),
            new AlertFormatter("", "https://eb.example/logos/", Set.of()), Clock.fixed(NOW, ZoneOffset.UTC), null,
            List.of(Duration.ofSeconds(2), Duration.ofSeconds(10)), waits::add);

    private final DigestItem job = new DigestItem(Ids.newId(), 7, 42, "Backend Engineer", "Acme", "https://x", 80);
    private final DigestItem other = new DigestItem(Ids.newId(), 8, 43, "Data Analyst", "Initech", "https://y", 70);
    private final DataAccessResourceFailureException blip = new DataAccessResourceFailureException("connection reset");

    @BeforeEach
    void everyoneIsDueTheirEveningMessage() {
        when(users.claimEvening(anyLong(), eq(TODAY))).thenReturn(true);
        when(alerts.digestQueue(any())).thenReturn(List.of(job));
    }

    /** Telegram throws these, one per call, then sends. */
    private void telegramFails(TelegramException... errors) {
        var stubbing = when(telegram.sendMessage(eq(42L), anyString(), any(), any()));
        for (TelegramException e : errors) {
            stubbing = stubbing.thenThrow(e);
        }
        stubbing.thenReturn(null);
    }

    // ------------------------------------------------------------------------------- retries

    /** The run is once a day: a 502 used to cost the user that day's digest, and the next run skipped its jobs. */
    @Test
    void aFailureThatMayPassIsTriedAgainAndTheDigestSentOnce() {
        telegramFails(new TelegramException(502, "Bad Gateway", null));

        assertThat(digest.sendAll()).isEqualTo(1);
        verify(telegram, times(2)).sendMessage(eq(42L), anyString(), any(), any());
        verify(alerts).markSentMany(List.of(job.alertId()), NOW);
        verify(users, never()).releaseEvening(anyLong(), any());
        assertThat(waits).containsExactly(Duration.ofSeconds(2));
    }

    @Test
    void networkErrorsAreTriedAgainWithALongerWaitEachTime() {
        telegramFails(new TelegramException(0, "network error: HttpTimeoutException", null),
                new TelegramException(503, "Service Unavailable", null));

        assertThat(digest.sendAll()).isEqualTo(1);
        verify(telegram, times(3)).sendMessage(eq(42L), anyString(), any(), any());
        assertThat(waits).containsExactly(Duration.ofSeconds(2), Duration.ofSeconds(10));
    }

    @Test
    void aRateLimitWaitsWhatTelegramAsks() {
        telegramFails(new TelegramException(429, "Too Many Requests", Duration.ofSeconds(5)));

        assertThat(digest.sendAll()).isEqualTo(1);
        assertThat(waits).containsExactly(Duration.ofSeconds(5));
    }

    @Test
    void aRateLimitLongerThanTheRunCanWaitEndsTheAttempts() {
        telegramFails(new TelegramException(429, "Too Many Requests", Duration.ofSeconds(31)));

        assertThat(digest.sendAll()).isZero();
        verify(telegram, times(1)).sendMessage(eq(42L), anyString(), any(), any());
        assertThat(waits).isEmpty();
        verify(users).releaseEvening(7, TODAY);
    }

    @Test
    void aBlockedUserIsNotTriedAgain() {
        telegramFails(new TelegramException(403, "Forbidden: bot was blocked by the user", null));

        assertThat(digest.sendAll()).isZero();
        verify(telegram, times(1)).sendMessage(eq(42L), anyString(), any(), any());
        verify(users).updateStatus(7, User.Status.BLOCKED);
        verify(users).releaseEvening(7, TODAY);
        verify(alerts, never()).markSentMany(any(), any());
        assertThat(waits).isEmpty();
    }

    @Test
    void otherClientErrorsAreNotTriedAgain() {
        telegramFails(new TelegramException(400, "Bad Request: can't parse entities", null));

        assertThat(digest.sendAll()).isZero();
        verify(telegram, times(1)).sendMessage(eq(42L), anyString(), any(), any());
        verify(users, never()).updateStatus(anyLong(), any());
        assertThat(waits).isEmpty();
    }

    /** After the last attempt the claim goes back, as before, and the jobs stay queued. */
    @Test
    void afterTheLastAttemptTheClaimIsGivenBack() {
        when(telegram.sendMessage(eq(42L), anyString(), any(), any()))
                .thenThrow(new TelegramException(502, "Bad Gateway", null));

        assertThat(digest.sendAll()).isZero();
        verify(telegram, times(3)).sendMessage(eq(42L), anyString(), any(), any());
        verify(users).releaseEvening(7, TODAY);
        verify(alerts, never()).markSentMany(any(), any());
        verify(alerts, never()).markSkippedMany(any());
    }

    // ------------------------------------------------------------------------------- one user's error

    /** A database blip for one user used to end the run: nobody after them, no quiet-day notes, no cleanup. */
    @Test
    void anErrorForOneUserLeavesTheNextUserTheNotesAndTheCleanup() {
        when(alerts.digestQueue(any())).thenReturn(List.of(job, other));
        when(alerts.eveningRecipients(any())).thenReturn(List.of(new EveningRecipient(9, 44, 2, 30)));
        when(users.claimEvening(7, TODAY)).thenThrow(blip);

        assertThat(digest.sendAll()).isEqualTo(1);
        verify(telegram, never()).sendMessage(eq(42L), anyString(), any(), any());
        verify(users, never()).releaseEvening(eq(7L), any()); // it never had the claim
        verify(telegram).sendMessage(eq(43L), anyString(), any(), any());
        verify(alerts).markSentMany(List.of(other.alertId()), NOW);
        verify(telegram).sendMessage(eq(44L), anyString(), any(), any()); // the quiet-day note
        verify(alerts).skipUnsentDigests(any());
    }

    @Test
    void anErrorForOneQuietDayNoteLeavesTheNextNoteAndTheCleanup() {
        when(alerts.digestQueue(any())).thenReturn(List.of());
        when(alerts.eveningRecipients(any()))
                .thenReturn(List.of(new EveningRecipient(7, 42, 0, 30), new EveningRecipient(8, 43, 0, 30)));
        when(users.claimEvening(7, TODAY)).thenThrow(blip);

        digest.sendAll();
        verify(telegram).sendMessage(eq(43L), anyString(), any(), any());
        verify(alerts).skipUnsentDigests(any());
    }

    /** A message that wasn't sent gives its claim back, also when the error isn't Telegram's. */
    @Test
    void anErrorWhileSendingGivesTheClaimBack() {
        when(alerts.digestQueue(any())).thenReturn(List.of(job, other));
        telegramFails(new TelegramException(403, "Forbidden: bot was blocked by the user", null));
        doThrow(blip).when(users).updateStatus(7, User.Status.BLOCKED);

        assertThat(digest.sendAll()).isEqualTo(1);
        verify(users).releaseEvening(7, TODAY);
        verify(alerts, never()).markSentMany(eq(List.of(job.alertId())), any());
        verify(telegram).sendMessage(eq(43L), anyString(), any(), any());
    }

    /** Sent is sent: giving the claim back would let a second delivery of the call send the digest again. */
    @Test
    void aDigestSentKeepsItsClaimWhenMarkingItFails() {
        when(alerts.digestQueue(any())).thenReturn(List.of(job, other));
        doThrow(blip).when(alerts).markSentMany(List.of(job.alertId()), NOW);

        assertThat(digest.sendAll()).isEqualTo(2);
        verify(users, never()).releaseEvening(anyLong(), any());
        verify(alerts).markSentMany(List.of(other.alertId()), NOW);
        verify(alerts).skipUnsentDigests(any());
    }

    // ------------------------------------------------------------------------------- the window

    /**
     * Today's run starts half an hour later in the day than yesterday's (QStash delivered it late). With a window of
     * exactly 24 h, an alert created just after yesterday's query was in neither run's window, and the cleanup
     * skipped it unseen.
     */
    @Test
    void aRunLaterInTheDayThanYesterdaysStillSeesWhatCameAfterYesterdaysQuery() {
        Instant yesterdaysQuery = NOW.minus(Duration.ofHours(24)).minus(Duration.ofMinutes(30));
        Instant createdJustAfter = yesterdaysQuery.plusSeconds(1);

        digest.sendAll();
        ArgumentCaptor<Instant> from = ArgumentCaptor.forClass(Instant.class);
        verify(alerts).digestQueue(from.capture());
        assertThat(createdJustAfter).isAfterOrEqualTo(from.getValue()); // in today's digest
        ArgumentCaptor<Instant> cutoff = ArgumentCaptor.forClass(Instant.class);
        verify(alerts).skipUnsentDigests(cutoff.capture());
        assertThat(createdJustAfter).isAfterOrEqualTo(cutoff.getValue()); // and not skipped
    }

    /**
     * The cleanup skips only what is older than this run's window, which no later run reaches. A cutoff later than
     * the window's start would skip alerts a second delivery of the call would still send, such as those of a user
     * whose send failed.
     */
    @Test
    void theCleanupStopsWhereTheWindowStarts() {
        digest.sendAll();

        ArgumentCaptor<Instant> from = ArgumentCaptor.forClass(Instant.class);
        verify(alerts).digestQueue(from.capture());
        verify(alerts).skipUnsentDigests(from.getValue());
        assertThat(from.getValue()).isEqualTo(NOW.minus(DigestService.WINDOW));
        // The quiet-day note still counts the last 24 hours.
        verify(alerts).eveningRecipients(NOW.minus(Duration.ofHours(24)));
    }
}
