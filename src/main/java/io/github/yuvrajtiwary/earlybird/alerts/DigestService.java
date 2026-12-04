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
 * The 20:00 IST digest (spec 3.10): for each user, one message with up to 10 digest alerts from the last 24
 * hours, best first. Those are marked sent; the rest (beyond 10, or older) are skipped so they don't pile up.
 * Everyone else who is set up gets a short quiet-day note instead (issue #89).
 */
public class DigestService {

    private static final Logger log = LoggerFactory.getLogger(DigestService.class);
    static final int MAX_ITEMS = 10;

    private final AlertRepository alerts;
    private final UserRepository users;
    private final TelegramApi telegram;
    private final RateLimiter perChat;
    private final AlertFormatter formatter;
    private final Clock clock;
    private final String cardUrl;

    /** @param cardUrl the "evening digest" header card shown above the message (issue #20), or null for none */
    public DigestService(AlertRepository alerts, UserRepository users, TelegramApi telegram, RateLimiter perChat,
            AlertFormatter formatter, Clock clock, String cardUrl) {
        this.cardUrl = cardUrl;
        this.alerts = alerts;
        this.users = users;
        this.telegram = telegram;
        this.perChat = perChat;
        this.formatter = formatter;
        this.clock = clock;
    }

    /** @return the number of users who got a digest */
    public int sendAll() {
        Instant since = clock.instant().minus(Duration.ofHours(24));
        LocalDate today = LocalDate.ofInstant(clock.instant(), DailyCaps.INDIA);
        Map<Long, List<DigestItem>> byUser = alerts.digestQueue(since).stream()
                .collect(Collectors.groupingBy(DigestItem::userId, LinkedHashMap::new, Collectors.toList()));
        // Worked out before any digest is sent, so nobody gets both a digest and the quiet-day note.
        List<EveningRecipient> quiet = alerts.eveningRecipients(since).stream()
                .filter(r -> !byUser.containsKey(r.userId()))
                .toList();
        int sent = 0;
        for (List<DigestItem> items : byUser.values()) {
            List<DigestItem> top = items.subList(0, Math.min(MAX_ITEMS, items.size()));
            List<UUID> rest = items.subList(top.size(), items.size()).stream().map(DigestItem::alertId).toList();
            if (sendOnce(top.getFirst().userId(), top.getFirst().chatId(), formatter.digest(top), "Digest", today)) {
                alerts.markSentMany(top.stream().map(DigestItem::alertId).toList(), clock.instant());
                alerts.markSkippedMany(rest);
                sent++;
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
            if (sendOnce(r.userId(), r.chatId(), formatter.quietDay(r.alertsToday(), r.newPostings()), "Quiet-day note",
                    today)) {
                notes++;
            }
        }
        int dropped = alerts.skipUnsentDigests(since);
        log.info("Digest: sent to {} users, quiet-day note to {}, {} stale digest alerts dropped", sent, notes,
                dropped);
        return sent;
    }

    /**
     * Issue #188: at most one evening message per user and IST day, so a second delivery of the digest call sends
     * nothing twice. A message that couldn't be sent gives its claim back for a retry.
     */
    private boolean sendOnce(long userId, long chatId, String html, String what, LocalDate today) {
        if (!users.claimEvening(userId, today)) {
            return false; // already had today's digest or note
        }
        if (send(userId, chatId, html, what)) {
            return true;
        }
        users.releaseEvening(userId, today);
        return false;
    }

    /** One evening message under the digest card; false if it couldn't be sent. */
    private boolean send(long userId, long chatId, String html, String what) {
        try {
            perChat.acquire("chat:" + chatId, Notifier.PER_CHAT);
            telegram.sendMessage(chatId, html, null, cardUrl);
            return true;
        } catch (TelegramException e) {
            if (e.blockedByUser()) {
                users.updateStatus(userId, User.Status.BLOCKED);
            }
            log.warn("{} for user {} failed: {}", what, userId, e.getMessage());
            return false;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }
}
