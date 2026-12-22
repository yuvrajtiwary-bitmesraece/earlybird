package io.github.yuvrajtiwary.earlybird.alerts;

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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The 20:00 IST digest (spec 3.10): for each user, one message with up to 10 digest alerts from the last day
 * ({@link #WINDOW}), best first. Those are marked sent; the rest (beyond 10, or older) are skipped so they don't pile
 * up. Everyone else who is set up gets a short quiet-day note instead (issue #89).
 */
public class DigestService {

    private static final Logger log = LoggerFactory.getLogger(DigestService.class);
    static final int MAX_ITEMS = 10;
    /**
     * How far back the run looks for queued digest alerts: 24 hours plus 2, so a run that starts later than the day
     * before (QStash delivering late) leaves no gap after the previous run's query. With exactly 24, alerts created in
     * that gap were in neither run's window, and the cleanup skipped them unseen. The overlap sends nothing twice: an
     * alert sent is no longer queued, one past a user's top 10 is skipped, and {@code users.last_evening_on} allows
     * one evening message per user and IST day.
     */
    static final Duration WINDOW = Duration.ofHours(26);
    /** What the quiet-day note counts: the last 24 hours. */
    static final Duration DAY = Duration.ofHours(24);
    /**
     * A 429 that asks for a longer wait ends that user's attempts: TelegramApi has already waited out one 429, and
     * everyone after them in the run would wait too.
     */
    static final Duration MAX_RETRY_AFTER = Duration.ofSeconds(30);

    /** How a retry waits; tests pass one that only records the wait. */
    @FunctionalInterface
    interface Pause {
        void sleep(Duration duration) throws InterruptedException;
    }

    private final AlertRepository alerts;
    private final UserRepository users;
    private final TelegramApi telegram;
    private final RateLimiter perChat;
    private final AlertFormatter formatter;
    private final Clock clock;
    private final String cardUrl;
    private final List<Duration> backoff;
    private final Pause pause;

    /**
     * @param cardUrl the "evening digest" header card shown above the message (issue #20), or null for none
     * @param backoff the waits before each further attempt at a message that failed for a reason that may pass (a
     *                5xx, a network error, a 429): one entry per retry
     */
    public DigestService(AlertRepository alerts, UserRepository users, TelegramApi telegram, RateLimiter perChat,
            AlertFormatter formatter, Clock clock, String cardUrl, List<Duration> backoff) {
        this(alerts, users, telegram, perChat, formatter, clock, cardUrl, backoff, Thread::sleep);
    }

    DigestService(AlertRepository alerts, UserRepository users, TelegramApi telegram, RateLimiter perChat,
            AlertFormatter formatter, Clock clock, String cardUrl, List<Duration> backoff, Pause pause) {
        this.cardUrl = cardUrl;
        this.alerts = alerts;
        this.users = users;
        this.telegram = telegram;
        this.perChat = perChat;
        this.formatter = formatter;
        this.clock = clock;
        this.backoff = List.copyOf(backoff);
        this.pause = pause;
    }

    /** @return the number of users who got a digest */
    public int sendAll() {
        Instant now = clock.instant();
        Instant from = now.minus(WINDOW);
        LocalDate today = LocalDate.ofInstant(now, DailyCaps.INDIA);
        Map<Long, List<DigestItem>> byUser = alerts.digestQueue(from).stream()
                .collect(Collectors.groupingBy(DigestItem::userId, LinkedHashMap::new, Collectors.toList()));
        // Worked out before any digest is sent, so nobody gets both a digest and the quiet-day note.
        List<EveningRecipient> quiet = alerts.eveningRecipients(now.minus(DAY)).stream()
                .filter(r -> !byUser.containsKey(r.userId()))
                .toList();
        // An error for one user (a database blip while claiming or marking) is logged and the run goes on with the
        // next one. It used to end the run: everyone after that user, the quiet-day notes and the cleanup waited for
        // the next evening, which no longer had those jobs in its window.
        int sent = 0;
        int failed = 0;
        for (List<DigestItem> items : byUser.values()) {
            long userId = items.getFirst().userId();
            try {
                List<DigestItem> top = items.subList(0, Math.min(MAX_ITEMS, items.size()));
                List<UUID> rest = items.subList(top.size(), items.size()).stream().map(DigestItem::alertId).toList();
                if (sendOnce(userId, top.getFirst().chatId(), formatter.digest(top), "Digest", today)) {
                    sent++; // it reached the user, even if marking it below fails
                    alerts.markSentMany(top.stream().map(DigestItem::alertId).toList(), clock.instant());
                    alerts.markSkippedMany(rest);
                }
            } catch (RuntimeException e) {
                failed++;
                log.warn("Digest for user {} failed: {}", userId, e.getClass().getName());
            }
            if (Thread.currentThread().isInterrupted()) {
                break;
            }
        }
        int notes = 0;
        for (EveningRecipient r : quiet) {
            if (Thread.currentThread().isInterrupted()) {
                break;
            }
            try {
                if (sendOnce(r.userId(), r.chatId(), formatter.quietDay(r.alertsToday(), r.newPostings()),
                        "Quiet-day note", today)) {
                    notes++;
                }
            } catch (RuntimeException e) {
                failed++;
                log.warn("Quiet-day note for user {} failed: {}", r.userId(), e.getClass().getName());
            }
        }
        // Only alerts from before this run's window: every later run's window starts later still, so none would send
        // them. Those this run left queued inside its window (a send that failed, a user who already had today's
        // message) stay for a later run whose window still holds them, such as a second delivery of this call.
        int dropped = alerts.skipUnsentDigests(from);
        log.info("Digest: sent to {} users, quiet-day note to {}, {} failed, {} stale digest alerts dropped", sent,
                notes, failed, dropped);
        return sent;
    }

    /**
     * Issue #188: at most one evening message per user and IST day, so a second delivery of the digest call sends
     * nothing twice. A message that couldn't be sent gives its claim back for a retry, also when sending threw. A
     * message that was sent keeps it, even if marking its jobs sent then fails: the user had this evening's message.
     */
    private boolean sendOnce(long userId, long chatId, String html, String what, LocalDate today) {
        if (!users.claimEvening(userId, today)) {
            return false; // already had today's digest or note
        }
        boolean sent = false;
        try {
            sent = send(userId, chatId, html, what);
        } finally {
            if (!sent) {
                users.releaseEvening(userId, today);
            }
        }
        return sent;
    }

    /**
     * One evening message under the digest card; false if it couldn't be sent. The run happens once a day and
     * nothing calls it again, so a failure that may pass (a 5xx, a network error, a 429) is tried again after each
     * {@link #backoff} wait, or a 429's retry_after; one failed call used to cost the user that day's digest. A 403
     * (the user blocked the bot) or any other 4xx is final: trying again can't help.
     */
    private boolean send(long userId, long chatId, String html, String what) {
        for (int attempt = 1; ; attempt++) {
            try {
                perChat.acquire("chat:" + chatId, Notifier.PER_CHAT);
                telegram.sendMessage(chatId, html, null, cardUrl);
                return true;
            } catch (TelegramException e) {
                if (e.blockedByUser()) {
                    users.updateStatus(userId, User.Status.BLOCKED);
                }
                Duration wait = retryWait(e, attempt);
                if (wait == null || Thread.currentThread().isInterrupted()) {
                    log.warn("{} for user {} failed: {}", what, userId, e.getMessage());
                    return false;
                }
                log.info("{} for user {} failed, trying again in {} ms: {}", what, userId, wait.toMillis(),
                        e.getMessage());
                if (!sleep(wait)) {
                    return false;
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
    }

    /** How long to wait before another attempt after {@code attempt} failed with {@code e}; null for no more. */
    private Duration retryWait(TelegramException e, int attempt) {
        int code = e.errorCode();
        boolean mayPass = code == 0 || code == 429 || code >= 500; // 0: a network error or timeout
        if (!mayPass || attempt > backoff.size()) {
            return null;
        }
        if (code == 429 && e.retryAfter() != null) {
            return e.retryAfter().compareTo(MAX_RETRY_AFTER) <= 0 ? e.retryAfter() : null;
        }
        return backoff.get(attempt - 1);
    }

    /** @return false if interrupted (shutting down): no more attempts */
    private boolean sleep(Duration wait) {
        try {
            pause.sleep(wait);
            return true;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }
}
