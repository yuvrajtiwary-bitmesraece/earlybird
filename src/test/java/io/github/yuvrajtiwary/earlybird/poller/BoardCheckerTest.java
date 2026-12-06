package io.github.yuvrajtiwary.earlybird.poller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.github.yuvrajtiwary.earlybird.events.EventBus;
import io.github.yuvrajtiwary.earlybird.events.Topic;
import io.github.yuvrajtiwary.earlybird.persistence.Board;
import io.github.yuvrajtiwary.earlybird.persistence.BoardRepository;
import io.github.yuvrajtiwary.earlybird.persistence.Posting;
import io.github.yuvrajtiwary.earlybird.persistence.PostingRepository;
import io.github.yuvrajtiwary.earlybird.persistence.Source;
import io.github.yuvrajtiwary.earlybird.sources.JobSource;
import io.github.yuvrajtiwary.earlybird.sources.JobSource.FetchResult;
import io.github.yuvrajtiwary.earlybird.sources.JobSources;
import io.github.yuvrajtiwary.earlybird.sources.SourceException;
import io.github.yuvrajtiwary.earlybird.sources.SourceException.Kind;
import io.github.yuvrajtiwary.earlybird.sources.SourceJob;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.LongStream;
import org.mockito.ArgumentCaptor;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionTemplate;

class BoardCheckerTest {

    private static final Instant NOW = Instant.parse("2026-12-02T10:30:00Z");

    private static Board board(String company, String token) {
        return new Board(9, Source.ASHBY, token, company, false, 180, Instant.EPOCH, Instant.EPOCH, Instant.EPOCH, 20,
                null, 12, Instant.EPOCH, 0, null);
    }

    /** Issues #108 and #114: the log line says which board stopped, why, and that it is retried nightly. */
    @Test
    void theDisabledMessageSaysWhichBoardStoppedAndWhy() {
        String text = BoardChecker.disabledMessage(board("R&D Labs", "rnd"),
                "404 Not Found: api.ashbyhq.com/posting-api/job-board/rnd");

        assertThat(text).startsWith("Stopped checking R&D Labs's job board (board 9, ashby rnd) after 20 failed checks")
                .contains(": 404 Not Found: api.ashbyhq.com/posting-api/job-board/rnd.", "moved or closed the board",
                        "retries it every night");
    }

    @Test
    void onlyA404BlamesAMovedBoard() {
        assertThat(BoardChecker.disabledMessage(board("Acme", "acme"), "timed out after 20 s"))
                .contains(": timed out after 20 s.").doesNotContain("moved or closed");
        assertThat(BoardChecker.disabledMessage(board("Acme", "acme"), null)).contains(": null.");
    }

    // Issue #124: a call the source didn't send, because it is pausing after a 429, isn't a failed check.

    private final JobSources sources = mock(JobSources.class);
    private final JobSource workday = mock(JobSource.class);
    private final BoardRepository boards = mock(BoardRepository.class);
    private final PostingRepository postings = mock(PostingRepository.class);
    private final TransactionTemplate transaction = mock(TransactionTemplate.class);
    private final EventBus bus = mock(EventBus.class);
    private final BoardChecker checker = new BoardChecker(sources, boards, postings, bus,
            transaction, Clock.fixed(NOW, ZoneOffset.UTC), new SimpleMeterRegistry());
    /** A Workday board checked before, so not a baseline, that failed once already with a real 429. */
    private final Board checkedBefore = new Board(7, Source.WORKDAY, "acme.wd1.Careers", "Acme", true, 720, NOW,
            NOW.minusSeconds(720), NOW.minusSeconds(1440), 1, "429 Too Many Requests", 30, Instant.EPOCH, 0,
            "full:2026-12-02");
    private final SourceException paused = new SourceException(Kind.DEFERRED, 0, Duration.ofSeconds(90),
            "Workday is pausing after a 429; not sent", null);

    /**
     * Issue #193: a board that stops closes its open jobs, so they leave /live and /jobs, and the closed events cancel
     * their queued alerts. They used to stay open for good.
     */
    @Test
    void aBoardThatStopsClosesItsJobs() {
        when(sources.get(Source.WORKDAY)).thenReturn(workday);
        when(workday.fetch(anyString(), any(), anyBoolean()))
                .thenThrow(new SourceException(Kind.NOT_FOUND, 404, null, "404 Not Found", null));
        when(boards.recordFailure(anyLong(), any(), any())).thenReturn(true); // this failure stops the board
        UUID job = UUID.randomUUID();
        when(postings.closeAllOpen(7, NOW)).thenReturn(List.of(job));
        when(bus.publish(any(), any(), any())).thenReturn(CompletableFuture.completedFuture(null));

        checker.check(checkedBefore);

        verify(postings).closeAllOpen(7, NOW);
        verify(bus).publish(eq(Topic.JOBS_CLOSED), eq(job.toString()), any());
    }

    /**
     * Issue #201: a 304 means the list is the one read last time, so jobs it already left out are missing once more.
     * They used to stay open until the board changed again, and for good on a board that emptied.
     */
    @Test
    @SuppressWarnings("unchecked")
    void aNotModifiedBoardStillClosesTheJobsItLeftOut() {
        when(sources.get(Source.WORKDAY)).thenReturn(workday);
        when(workday.fetch(anyString(), any(), anyBoolean())).thenReturn(new FetchResult.NotModified());
        when(transaction.execute(any())).thenAnswer(
                call -> call.<TransactionCallback<Object>>getArgument(0).doInTransaction(null));
        UUID gone = UUID.randomUUID();
        when(postings.markStillMissing(7, NOW, BoardDiffer.CLOSE_AFTER_MISSES)).thenReturn(List.of(gone));
        when(bus.publish(any(), any(), any())).thenReturn(CompletableFuture.completedFuture(null));

        BoardCheckResult result = checker.check(checkedBefore);

        assertThat(result.outcome()).isEqualTo(BoardCheckResult.Outcome.NOT_MODIFIED);
        assertThat(result.closedPostings()).isEqualTo(1);
        verify(boards).recordNotModified(7, NOW);
        verify(bus).publish(eq(Topic.JOBS_CLOSED), eq(gone.toString()), any());
    }

    @Test
    void aFailureThatDoesNotStopTheBoardClosesNothing() {
        when(sources.get(Source.WORKDAY)).thenReturn(workday);
        when(workday.fetch(anyString(), any(), anyBoolean()))
                .thenThrow(new SourceException(Kind.SERVER_ERROR, 503, null, "503", null));

        checker.check(checkedBefore);

        verify(postings, never()).closeAllOpen(anyLong(), any());
    }

    @Test
    void aBoardWhoseSourceIsPausingWaitsForThePauseWithoutAFailure() {
        when(sources.get(Source.WORKDAY)).thenReturn(workday);
        when(workday.fetch(anyString(), any(), anyBoolean())).thenThrow(paused);

        BoardCheckResult result = checker.check(checkedBefore);

        assertThat(result.outcome()).isEqualTo(BoardCheckResult.Outcome.DEFERRED);
        assertThat(result.failed()).isFalse();
        verify(boards).recordDeferred(7, NOW.plusSeconds(90 + 2 * 180)); // the pause, then board 7's spread
        verify(boards, never()).recordFailure(anyLong(), any(), any());
    }

    /**
     * Issue #190: a check that throws counts as a failure, so the board backs off and is disabled in time, instead of
     * staying due and crashing on every tick.
     */
    @Test
    void aCheckThatCrashesCountsAsAFailedCheck() {
        when(sources.get(Source.WORKDAY)).thenReturn(workday);
        when(workday.fetch(anyString(), any(), anyBoolean())).thenThrow(new IllegalStateException("parser bug"));

        BoardCheckResult result = checker.check(checkedBefore);

        assertThat(result.failed()).isTrue();
        verify(boards).recordFailure(7, NOW, "the check crashed: IllegalStateException");
    }

    /**
     * Issue #167: the boards a pause deferred come back over five ticks, a fifth at a time, not all in the second the
     * pause ends.
     */
    @Test
    void deferredBoardsComeBackSpreadOverFiveTicks() {
        Instant pauseEnds = Instant.parse("2026-12-03T13:38:07Z");
        assertThat(BoardChecker.deferredUntil(10, pauseEnds)).isEqualTo(pauseEnds);
        assertThat(BoardChecker.deferredUntil(7, pauseEnds)).isEqualTo(pauseEnds.plusSeconds(360));
        assertThat(BoardChecker.deferredUntil(14, pauseEnds)).isEqualTo(pauseEnds.plusSeconds(720));

        Map<Instant, Long> perTime = LongStream.range(48_000, 48_100).boxed()
                .collect(Collectors.groupingBy(id -> BoardChecker.deferredUntil(id, pauseEnds),
                        Collectors.counting()));
        assertThat(perTime).hasSize(5).allSatisfy((at, n) -> assertThat(n).isEqualTo(20));
    }

    @Test
    void aPauseWhileDescribingNewJobsDefersTheBoardAndWritesNothing() {
        when(sources.get(Source.WORKDAY)).thenReturn(workday);
        SourceJob fresh = new SourceJob("R1", "Software Engineer", "https://acme/job/R1", "Pune, India", List.of(),
                NOW, null);
        when(workday.fetch(anyString(), any(), anyBoolean()))
                .thenReturn(new FetchResult.Jobs(List.of(fresh), "full:2026-12-02", false));
        when(postings.findExternalIds(anyLong(), anyList())).thenReturn(Set.of());
        when(workday.describe(anyString(), anyList())).thenThrow(paused);

        BoardCheckResult result = checker.check(checkedBefore);

        assertThat(result.outcome()).isEqualTo(BoardCheckResult.Outcome.DEFERRED);
        verify(boards).recordDeferred(7, NOW.plusSeconds(90 + 2 * 180)); // the pause, then board 7's spread
        verify(boards, never()).recordFailure(anyLong(), any(), any());
        verify(transaction, never()).execute(any()); // nothing written: the jobs stay new for the next check
    }

    /**
     * Issue #145: a site that changes its job ids makes every listed job look new. Stored like a baseline: no detail
     * call per job, nothing announced unless posted in the last 48 hours.
     */
    @Test
    @SuppressWarnings("unchecked")
    void aFloodOfNewJobsIsStoredLikeABaselineWithoutDescribingEachOne() {
        when(sources.get(Source.WORKDAY)).thenReturn(workday);
        List<SourceJob> listed = IntStream.range(0, 150).mapToObj(i -> new SourceJob("R" + i, "Engineer " + i,
                "https://acme/job/R" + i, "Pune, India", List.of(), NOW.minus(Duration.ofDays(20)), null)).toList();
        when(workday.fetch(anyString(), any(), anyBoolean()))
                .thenReturn(new FetchResult.Jobs(listed, "full:2026-12-02", true));
        when(postings.findExternalIds(anyLong(), anyList())).thenReturn(Set.of());
        when(postings.insertAll(anyList())).thenAnswer(call -> call.getArgument(0));
        when(transaction.execute(any())).thenAnswer(
                call -> call.<TransactionCallback<Object>>getArgument(0).doInTransaction(null));

        BoardCheckResult result = checker.check(checkedBefore);

        verify(workday, never()).describe(anyString(), anyList());
        ArgumentCaptor<List<Posting>> rows = ArgumentCaptor.forClass(List.class);
        verify(postings).insertAll(rows.capture());
        assertThat(rows.getValue()).hasSize(150).allSatisfy(p -> {
            assertThat(p.baseline()).isTrue();
            assertThat(p.descriptionText()).isNull(); // not announced, so not tagged
        });
        assertThat(result.outcome()).isEqualTo(BoardCheckResult.Outcome.UPDATED);
    }

    @Test
    void aFloodIsManyNewJobsThatAreMostOfTheList() {
        assertThat(BoardDiffer.isFlood(150, 160)).isTrue();
        assertThat(BoardDiffer.isFlood(100, 120)).as("exactly the threshold").isFalse();
        assertThat(BoardDiffer.isFlood(150, 400)).as("a busy board growing").isFalse();
        assertThat(BoardDiffer.isFlood(30, 30)).as("a small board's normal day").isFalse();
    }
}
