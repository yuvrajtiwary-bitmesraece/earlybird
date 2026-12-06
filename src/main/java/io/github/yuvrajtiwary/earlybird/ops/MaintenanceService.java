package io.github.yuvrajtiwary.earlybird.ops;

import io.github.yuvrajtiwary.earlybird.common.AdminAlerts;
import io.github.yuvrajtiwary.earlybird.persistence.Board;
import io.github.yuvrajtiwary.earlybird.persistence.BoardRepository;
import io.github.yuvrajtiwary.earlybird.persistence.MaintenanceRepository;
import io.github.yuvrajtiwary.earlybird.poller.BoardChecker;
import io.github.yuvrajtiwary.earlybird.poller.CatchUp;
import io.github.yuvrajtiwary.earlybird.sources.BoardValidator;
import io.github.yuvrajtiwary.earlybird.sources.JobSources;
import io.github.yuvrajtiwary.earlybird.sources.SeedBoards.SeedBoard;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;

/**
 * The nightly job (03:30 IST, spec 3.3 and 3.4): retention cleanup, a second chance for disabled boards, then
 * catch-up of older open India jobs (issue #14).
 * Boards get disabled by failing 20 checks in a row (see BoardRepository); one that answers with jobs again is
 * re-enabled. Boards that stay dead stay off.
 *
 * <p>Issue #145: Supabase's free plan makes the database read-only past 500 MB. Above {@link #WARN_BYTES} the admin
 * hears once a day; above {@link #SHRINK_BYTES} closed postings are kept {@link #CLOSED_POSTINGS_WHEN_FULL} instead of
 * {@link #CLOSED_POSTINGS}, which frees the most room without touching an open job.
 */
public class MaintenanceService {

    private static final Logger log = LoggerFactory.getLogger(MaintenanceService.class);

    static final Duration CLOSED_POSTINGS = Duration.ofDays(60);
    static final Duration ALERTS = Duration.ofDays(180);
    static final Duration PROCESSED_EVENTS = Duration.ofDays(7);
    static final Duration TELEGRAM_UPDATES = Duration.ofDays(2);
    static final Duration TICKS = Duration.ofDays(30);
    /** Same as the tagging worker's limit: older untagged postings are never tagged. */
    static final Duration UNTAGGED_DESCRIPTIONS = Duration.ofDays(7);
    static final long WARN_BYTES = 400L * 1024 * 1024;
    static final long SHRINK_BYTES = 450L * 1024 * 1024;
    /**
     * Issue #193: no shorter than the repost window, or a job closed and posted again within it would be alerted as new.
     * It was 14 days.
     */
    static final Duration CLOSED_POSTINGS_WHEN_FULL = BoardChecker.REPOST_WINDOW;

    /** @param caughtUp older open India jobs given a description for tagging (issue #14) */
    public record Result(int closedPostings, int staleDescriptions, int alerts, int processedEvents,
            int telegramUpdates, int ticks, int boardsReEnabled, int caughtUp) {}

    private final MaintenanceRepository repository;
    private final BoardRepository boards;
    private final ObjectProvider<JobSources> sources;
    private final ObjectProvider<CatchUp> catchUp;
    private final Clock clock;
    private final ObjectProvider<AdminAlerts> admin;

    public MaintenanceService(MaintenanceRepository repository, BoardRepository boards,
            ObjectProvider<JobSources> sources, ObjectProvider<CatchUp> catchUp, Clock clock,
            ObjectProvider<AdminAlerts> admin) {
        this.repository = repository;
        this.boards = boards;
        this.sources = sources;
        this.catchUp = catchUp;
        this.clock = clock;
        this.admin = admin;
    }

    public Result run() {
        Instant now = clock.instant();
        boolean full = repository.databaseBytes() > SHRINK_BYTES;
        if (full) {
            log.warn("The database is over {} MB: keeping closed postings {} days instead of {}",
                    SHRINK_BYTES / (1024 * 1024), CLOSED_POSTINGS_WHEN_FULL.toDays(), CLOSED_POSTINGS.toDays());
        }
        // Issue #207: each step on its own, so one that fails (a board whose check throws, a timeout) doesn't skip
        // the rest, the database-size warning included. A failed step counts 0 and is logged.
        var result = new Result(
                step("closed postings", () -> repository.deleteClosedPostings(
                        now.minus(full ? CLOSED_POSTINGS_WHEN_FULL : CLOSED_POSTINGS))),
                step("stale descriptions", () -> repository.clearStaleDescriptions(now.minus(UNTAGGED_DESCRIPTIONS))),
                step("alerts", () -> repository.deleteAlerts(now.minus(ALERTS))),
                step("processed events", () -> repository.deleteProcessedEvents(now.minus(PROCESSED_EVENTS))),
                step("telegram updates", () -> repository.deleteTelegramUpdates(now.minus(TELEGRAM_UPDATES))),
                step("ticks", () -> repository.deleteTicks(now.minus(TICKS))),
                step("re-enabling boards", () -> reEnableBoardsThatAnswer(now)),
                step("catch-up", this::catchUp)); // after retention, so tonight's descriptions aren't cleared as stale
        log.info("Maintenance: {}", result);
        step("database size", () -> {
            warnIfLarge();
            return 0;
        });
        return result;
    }

    private static int step(String name, java.util.function.IntSupplier work) {
        try {
            return work.getAsInt();
        } catch (RuntimeException e) {
            log.error("Maintenance step '{}' failed; carrying on with the rest", name, e);
            return 0;
        }
    }

    private void warnIfLarge() {
        long bytes = repository.databaseBytes();
        AdminAlerts alerts = admin.getIfAvailable();
        if (bytes > WARN_BYTES && alerts != null) {
            alerts.notifyOncePerDay("database-size", "<b>The database is " + bytes / (1024 * 1024)
                    + " MB</b> of the free plan's 500 MB, after tonight's cleanup. Past 500 MB Supabase makes it "
                    + "read-only. Above " + SHRINK_BYTES / (1024 * 1024) + " MB, closed jobs are kept "
                    + CLOSED_POSTINGS_WHEN_FULL.toDays() + " days instead of " + CLOSED_POSTINGS.toDays() + ".");
        }
    }

    private int catchUp() {
        CatchUp c = catchUp.getIfAvailable();
        return c == null ? 0 : c.run().described();
    }

    private int reEnableBoardsThatAnswer(Instant now) {
        JobSources jobSources = sources.getIfAvailable();
        List<Board> disabled = boards.findDisabled();
        if (jobSources == null || disabled.isEmpty()) {
            return 0;
        }
        var reports = new BoardValidator(jobSources).validate(
                disabled.stream().map(b -> new SeedBoard(b.source(), b.token(), null, b.company())).toList());
        int reEnabled = 0;
        for (int i = 0; i < disabled.size(); i++) {
            if (reports.get(i).status() == BoardValidator.Status.OK) {
                boards.reEnable(disabled.get(i).id(), now);
                reEnabled++;
            }
        }
        return reEnabled;
    }
}
