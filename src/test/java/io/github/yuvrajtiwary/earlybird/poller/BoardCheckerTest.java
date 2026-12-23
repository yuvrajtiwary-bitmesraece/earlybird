package io.github.yuvrajtiwary.earlybird.poller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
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
import java.util.stream.Stream;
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
        when(postings.markStillMissing(7, NOW, BoardDiffer.CLOSE_AFTER_MISSES))
                .thenReturn(new PostingRepository.Misses(List.of(gone), 0));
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
        verify(boards).recordDeferred(Map.of(7L, NOW.plusSeconds(90 + 2 * 180))); // the pause, then board 7's spread
        verify(boards, never()).recordFailure(anyLong(), any(), any());
        verify(boards, never()).recordRateLimited(anyLong(), any(), any());
    }

    /**
     * Issue #226: a 429 backs the board off but can't turn it off. Workday's limit covers all its sites, so the board
     * that met it hadn't done anything wrong; turning it off closed every job it had open.
     */
    @Test
    void a429BacksTheBoardOffButNeverTurnsItOff() {
        when(sources.get(Source.WORKDAY)).thenReturn(workday);
        when(workday.fetch(anyString(), any(), anyBoolean()))
                .thenThrow(new SourceException(Kind.RATE_LIMITED, 429, "429 Too Many Requests: acme"));

        BoardCheckResult result = checker.check(checkedBefore);

        assertThat(result.failed()).isTrue();
        verify(boards).recordRateLimited(7, NOW, "429 Too Many Requests: acme");
        verify(boards, never()).recordFailure(anyLong(), any(), any());
        verify(postings, never()).closeAllOpen(anyLong(), any());
    }

    @Test
    void a429WhileDescribingNewJobsAlsoNeverTurnsTheBoardOff() {
        SourceJob fresh = new SourceJob("R9", "Engineer", "https://acme/job/R9", "Pune, India", List.of(), NOW, null);
        when(sources.get(Source.WORKDAY)).thenReturn(workday);
        when(workday.fetch(anyString(), any(), anyBoolean()))
                .thenReturn(new FetchResult.Jobs(List.of(fresh), "full:2026-12-02", false));
        when(postings.findExternalIds(anyLong(), anyList())).thenReturn(Set.of());
        when(workday.describe(anyString(), anyList()))
                .thenThrow(new SourceException(Kind.RATE_LIMITED, 429, "429 Too Many Requests: acme"));

        assertThat(checker.check(checkedBefore).failed()).isTrue();

        verify(boards).recordRateLimited(7, NOW, "describing new jobs: 429 Too Many Requests: acme");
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
        verify(boards).recordDeferred(Map.of(7L, NOW.plusSeconds(90 + 2 * 180))); // the pause, then board 7's spread
        verify(boards, never()).recordFailure(anyLong(), any(), any());
        verify(boards, never()).recordRateLimited(anyLong(), any(), any());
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
        when(postings.markListedChanges(anyLong(), any(), any(), any(), anyInt())).thenReturn(PostingRepository.Misses.NONE);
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

    // Issue #222: an unchanged list costs one batched board write, not a compare against the database.

    private static final String DAY = "full:2026-12-02";

    /** A Workday board in good standing whose row shows a successful check at {@code lastCheck}. */
    private static Board watched(Instant lastCheck) {
        return new Board(8, Source.WORKDAY, "acme.wd1.Careers", "Acme", true, 720, lastCheck.plusSeconds(720),
                lastCheck, lastCheck, 0, null, 2, Instant.EPOCH, 0, DAY);
    }

    private static SourceJob listedJob(String id) {
        return new SourceJob(id, "Software Engineer " + id, "https://acme/job/" + id, "Pune, India", List.of(),
                NOW.minus(Duration.ofDays(5)), null);
    }

    private static FetchResult.Jobs list(boolean complete, String... ids) {
        return new FetchResult.Jobs(Stream.of(ids).map(BoardCheckerTest::listedJob).toList(), DAY, complete);
    }

    @SuppressWarnings("unchecked")
    private void listsAreStoredAndSettled(FetchResult first, FetchResult... later) {
        when(sources.get(Source.WORKDAY)).thenReturn(workday);
        when(workday.fetch(anyString(), any(), anyBoolean())).thenReturn(first, later);
        when(postings.findExternalIds(anyLong(), anyList()))
                .thenAnswer(call -> Set.copyOf(call.<List<String>>getArgument(1)));
        when(postings.markListed(anyLong(), any(), anyBoolean(), any(), anyInt())).thenReturn(PostingRepository.Misses.NONE);
        when(postings.markListedChanges(anyLong(), any(), any(), any(), anyInt())).thenReturn(PostingRepository.Misses.NONE);
        when(transaction.execute(any())).thenAnswer(
                call -> call.<TransactionCallback<Object>>getArgument(0).doInTransaction(null));
    }

    @Test
    void anUnchangedListWritesOnlyTheBoardsTimes() {
        listsAreStoredAndSettled(list(true, "R1", "R2"), list(true, "R2", "R1"));

        assertThat(checker.check(watched(NOW.minusSeconds(720))).outcome()).isEqualTo(BoardCheckResult.Outcome.UPDATED);
        BoardCheckResult again = checker.check(watched(NOW)); // the row shows the first check

        assertThat(again.outcome()).isEqualTo(BoardCheckResult.Outcome.UNCHANGED);
        assertThat(again.jobs()).isEqualTo(2);
        assertThat(again.failed()).isFalse();
        verify(postings, times(1)).findExternalIds(anyLong(), anyList()); // only the first check compared
        verify(postings, times(1)).markListedChanges(anyLong(), any(), any(), any(), anyInt());
        verify(postings, never()).markListed(anyLong(), any(), anyBoolean(), any(), anyInt());
        verify(transaction, times(1)).execute(any());
        verify(boards).recordAnswered(List.of(BoardRepository.Answered.listed(8, NOW, 2, DAY)));
    }

    /** A board with no openings, listed empty again, writes only its times too. */
    @Test
    void anUnchangedEmptyListWritesOnlyTheBoardsTimes() {
        listsAreStoredAndSettled(list(true), list(true));

        assertThat(checker.check(watched(NOW.minusSeconds(720))).outcome()).isEqualTo(BoardCheckResult.Outcome.UPDATED);
        BoardCheckResult again = checker.check(watched(NOW));

        assertThat(again.outcome()).isEqualTo(BoardCheckResult.Outcome.UNCHANGED);
        verify(transaction, times(1)).execute(any());
        verify(boards).recordAnswered(List.of(BoardRepository.Answered.listed(8, NOW, 0, DAY)));
    }

    @Test
    void aChangedListSendsOnlyWhatChanged() {
        listsAreStoredAndSettled(list(true, "R1", "R2"), list(true, "R1", "R3"));

        checker.check(watched(NOW.minusSeconds(720)));
        assertThat(checker.check(watched(NOW)).outcome()).isEqualTo(BoardCheckResult.Outcome.UPDATED);

        // Issue #243: R1 was in the last list, so it is stored; only R3 is looked up.
        verify(postings).findExternalIds(8, List.of("R1", "R2"));
        verify(postings).findExternalIds(8, List.of("R3"));
        // Issue #255: the last list was the whole list and left nothing counting misses, so the board's open jobs
        // are R1 and R2. R2 left (a miss), and R3, stored, is back.
        verify(postings).markListedChanges(8, List.of("R2"), Set.of("R3"), NOW, BoardDiffer.CLOSE_AFTER_MISSES);
        verify(postings, never()).markListed(anyLong(), any(), anyBoolean(), any(), anyInt());
    }

    /** A partial list (Workday's newest jobs) says nothing about the jobs it left out: applied as a list, as before. */
    @Test
    void aPartialListIsAppliedAsAList() {
        listsAreStoredAndSettled(list(true, "R1", "R2"), list(false, "R1", "R3"));

        checker.check(watched(NOW.minusSeconds(720)));
        checker.check(watched(NOW));

        verify(postings).markListed(8, List.of("R1", "R3"), false, NOW, BoardDiffer.CLOSE_AFTER_MISSES);
        verify(postings, times(1)).markListedChanges(anyLong(), any(), any(), any(), anyInt()); // the first only
    }

    /** After a partial list, the open jobs aren't known exactly, so the next whole list goes in full. */
    @Test
    void aWholeListAfterAPartialOneIsAppliedInFull() {
        listsAreStoredAndSettled(list(true, "R1"), list(false, "R1", "R2"), list(true, "R1", "R2", "R3"));

        checker.check(watched(NOW.minusSeconds(720)));
        checker.check(watched(NOW.minusSeconds(1)));
        checker.check(watched(NOW));

        verify(postings).markListed(8, List.of("R1", "R2", "R3"), true, NOW, BoardDiffer.CLOSE_AFTER_MISSES);
    }

    @Test
    void theIdsThatLeftAListAreTheOnesNotInTheNewOne() {
        String[] now = BoardChecker.sorted(List.of("R3", "R1"));

        assertThat(BoardChecker.notIn(BoardChecker.sorted(List.of("R1", "R2", "R4")), now)).containsExactly("R2", "R4");
        assertThat(BoardChecker.notIn(new String[0], now)).isEmpty();
        assertThat(BoardChecker.notIn(now, new String[0])).containsExactly("R1", "R3");
    }

    /**
     * Issue #253: the first check after a restart has no last list. It reads the board's open jobs, which are stored,
     * and looks up only the others, instead of sending the whole list to be looked up.
     */
    @Test
    void aCheckWithNoLastListLooksUpOnlyTheJobsThatArentOpen() {
        listsAreStoredAndSettled(list(true, "R1", "R2", "R3"));
        when(postings.findOpenExternalIds(8)).thenReturn(List.of("R2", "R9", "R1"));

        assertThat(checker.check(watched(NOW)).outcome()).isEqualTo(BoardCheckResult.Outcome.UPDATED);

        verify(postings).findExternalIds(8, List.of("R3"));
        // Issue #255: the open jobs were just read, so only what changed goes: R9 left, R3 (stored, closed) is back.
        verify(postings).markListedChanges(8, List.of("R9"), Set.of("R3"), NOW, BoardDiffer.CLOSE_AFTER_MISSES);
        verify(workday, never()).describe(anyString(), anyList()); // R3 is stored (closed), so nothing is new
    }

    /** A listed job that is neither open nor stored is new, as before. */
    @Test
    @SuppressWarnings("unchecked")
    void aJobNeitherOpenNorStoredIsNewAfterARestart() {
        listsAreStoredAndSettled(list(true, "R1", "R3"));
        when(postings.findOpenExternalIds(8)).thenReturn(List.of("R1"));
        when(postings.findExternalIds(anyLong(), anyList())).thenReturn(Set.of());
        when(workday.describe(anyString(), anyList())).thenAnswer(call -> call.<List<SourceJob>>getArgument(1).stream()
                .map(j -> new SourceJob(j.externalId(), j.title(), j.url(), j.locationRaw(), j.departments(),
                        j.publishedAt(), "Described."))
                .toList());
        when(postings.insertAll(anyList())).thenAnswer(call -> call.getArgument(0));
        when(bus.publish(any(), any(), any())).thenReturn(CompletableFuture.completedFuture(null));

        checker.check(watched(NOW));

        verify(postings).findExternalIds(8, List.of("R3"));
        ArgumentCaptor<List<Posting>> rows = ArgumentCaptor.forClass(List.class);
        verify(postings).insertAll(rows.capture());
        assertThat(rows.getValue()).extracting(Posting::externalId).containsExactly("R3");
    }

    /** A baseline has nothing stored to read, so it doesn't ask. */
    @Test
    void aBaselineDoesntReadOpenJobs() {
        when(sources.get(Source.ASHBY)).thenReturn(workday);
        when(workday.fetch(anyString(), any(), anyBoolean())).thenReturn(new FetchResult.Jobs(List.of(), null, true));
        when(transaction.execute(any())).thenAnswer(
                call -> call.<TransactionCallback<Object>>getArgument(0).doInTransaction(null));
        when(postings.markListed(anyLong(), any(), anyBoolean(), any(), anyInt())).thenReturn(PostingRepository.Misses.NONE);
        Board fresh = new Board(9, Source.ASHBY, "acme", "Acme", true, 180, null, null, null, 0, null, 0, Instant.EPOCH,
                0, null);

        checker.check(fresh);

        verify(postings, never()).findOpenExternalIds(anyLong());
    }

    /**
     * Issue #226: describing stopped at a 429 after R1, so R2 wasn't stored. The same list next time must still be
     * compared, or R2 would never be found.
     */
    @Test
    void aJobDescribingLeftOutIsLookedForAgainInTheSameList() {
        listsAreStoredAndSettled(list(true, "R1", "R2"), list(true, "R1", "R2"));
        when(postings.findExternalIds(anyLong(), anyList())).thenReturn(Set.of());
        SourceJob r1 = listedJob("R1");
        when(workday.describe(anyString(), anyList())).thenReturn(List.of(new SourceJob(r1.externalId(), r1.title(),
                r1.url(), r1.locationRaw(), r1.departments(), r1.publishedAt(), "Described.")));

        checker.check(watched(NOW.minusSeconds(720)));
        assertThat(checker.check(watched(NOW)).outcome()).isEqualTo(BoardCheckResult.Outcome.UPDATED);

        verify(postings, times(2)).findExternalIds(anyLong(), anyList());
        verify(workday, times(2)).describe(anyString(), anyList());
    }

    /** A job left out once is still open and counts one miss; the same list again must give it the second. */
    @Test
    void aJobStillCountingMissesIsComparedAgain() {
        listsAreStoredAndSettled(list(true, "R1"), list(true, "R1"));
        when(postings.markListedChanges(anyLong(), any(), any(), any(), anyInt()))
                .thenReturn(new PostingRepository.Misses(List.of(), 1));

        checker.check(watched(NOW.minusSeconds(720)));
        assertThat(checker.check(watched(NOW)).outcome()).isEqualTo(BoardCheckResult.Outcome.UPDATED);

        // Issue #255: a job counting misses is open but not in the last list, so the open jobs aren't known: in full.
        verify(postings, times(1)).markListedChanges(anyLong(), any(), any(), any(), anyInt());
        verify(postings).markListed(8, List.of("R1"), true, NOW, BoardDiffer.CLOSE_AFTER_MISSES);
    }

    /** The row shows another check than ours (a failure since, a re-enable, another process): compared in full. */
    @Test
    void aBoardRowThatMovedOnIsComparedInFull() {
        listsAreStoredAndSettled(list(true, "R1"), list(true, "R1"), list(true, "R1"));

        checker.check(watched(NOW.minusSeconds(720)));
        assertThat(checker.check(watched(NOW.minusSeconds(1))).outcome()).isEqualTo(BoardCheckResult.Outcome.UPDATED);
        Board failedSince = new Board(8, Source.WORKDAY, "acme.wd1.Careers", "Acme", true, 720, NOW, NOW, NOW, 1,
                "503", 1, Instant.EPOCH, 0, DAY);
        assertThat(checker.check(failedSince).outcome()).isEqualTo(BoardCheckResult.Outcome.UPDATED);

        verify(postings, times(3)).findExternalIds(anyLong(), anyList());
    }

    /** A partial list closes nothing, so whether a job it left out counts misses doesn't matter. */
    @Test
    void anUnchangedPartialListWritesOnlyTheBoardsTimes() {
        listsAreStoredAndSettled(list(false, "R1", "R2"), list(false, "R1", "R2"), list(true, "R1", "R2"));

        checker.check(watched(NOW.minusSeconds(720)));
        assertThat(checker.check(watched(NOW)).outcome()).isEqualTo(BoardCheckResult.Outcome.UNCHANGED);
        // The day's whole list has the same ids, but it is the first to count misses: compared in full.
        assertThat(checker.check(watched(NOW)).outcome()).isEqualTo(BoardCheckResult.Outcome.UPDATED);

        verify(postings, times(1)).markListed(anyLong(), any(), eq(true), any(), anyInt());
    }

    @Test
    void aNotModifiedBoardWithNothingLeftOutWritesOnlyTheBoardsTimes() {
        listsAreStoredAndSettled(list(true, "R1"), new FetchResult.NotModified());

        checker.check(watched(NOW.minusSeconds(720)));
        BoardCheckResult again = checker.check(watched(NOW));

        assertThat(again.outcome()).isEqualTo(BoardCheckResult.Outcome.NOT_MODIFIED);
        verify(postings, never()).markStillMissing(anyLong(), any(), anyInt());
        verify(transaction, times(1)).execute(any());
        verify(boards).recordAnswered(List.of(BoardRepository.Answered.notModified(8, NOW)));
    }

    @Test
    void anUnchangedListIsStillComparedInFullEverySixHours() {
        MovableClock clock = new MovableClock(NOW);
        BoardChecker checker = new BoardChecker(sources, boards, postings, bus, transaction, clock,
                new SimpleMeterRegistry());
        listsAreStoredAndSettled(list(true, "R1"), list(true, "R1"), list(true, "R1"));

        checker.check(watched(NOW.minusSeconds(720)));
        clock.now = NOW.plus(Duration.ofHours(5));
        assertThat(checker.check(watched(NOW)).outcome()).isEqualTo(BoardCheckResult.Outcome.UNCHANGED);
        clock.now = NOW.plus(BoardChecker.FULL_COMPARE_EVERY);
        assertThat(checker.check(watched(NOW.plus(Duration.ofHours(5)))).outcome())
                .isEqualTo(BoardCheckResult.Outcome.UPDATED);
    }

    @Test
    void checkTimesAreWholeMicrosecondsAsTheDatabaseStoresThem() {
        Instant precise = Instant.parse("2026-12-02T10:30:00.123456789Z");
        BoardChecker checker = new BoardChecker(sources, boards, postings, bus, transaction,
                Clock.fixed(precise, ZoneOffset.UTC), new SimpleMeterRegistry());
        listsAreStoredAndSettled(list(true, "R1"));

        checker.check(watched(NOW));

        verify(boards).recordSuccess(8, Instant.parse("2026-12-02T10:30:00.123456Z"), 1, DAY);
    }

    /** A list's ids are kept sorted, so the same jobs in another order are the same list. */
    @Test
    void aListsIdsAreComparedWhateverTheirOrderButNotWhereTheySplit() {
        assertThat(BoardChecker.sorted(List.of("b", "a"))).isEqualTo(BoardChecker.sorted(List.of("a", "b")));
        assertThat(BoardChecker.sorted(List.of("ab", "c"))).isNotEqualTo(BoardChecker.sorted(List.of("a", "bc")));
        assertThat(BoardChecker.sorted(List.of("a"))).isNotEqualTo(BoardChecker.sorted(List.of("a", "a")));
    }

    @Test
    void aBatchWritesEveryBoardInOneStatementAndNeverThrows() {
        BoardChecker.Batch batch = checker.batch();
        batch.answered(BoardRepository.Answered.notModified(1, NOW));
        batch.answered(BoardRepository.Answered.listed(2, NOW, 5, null));
        batch.deferred(3, NOW.plusSeconds(90));
        doThrow(new IllegalStateException("database down")).when(boards).recordAnswered(anyList());

        batch.flush(); // logged; those boards are simply due again next tick

        verify(boards).recordAnswered(List.of(BoardRepository.Answered.notModified(1, NOW),
                BoardRepository.Answered.listed(2, NOW, 5, null)));
        batch.flush();
        verify(boards).recordAnswered(List.of()); // the failed ones aren't written twice
    }

    private static final class MovableClock extends Clock {

        Instant now;

        MovableClock(Instant now) {
            this.now = now;
        }

        @Override
        public ZoneOffset getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(java.time.ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }
    }

    @Test
    void aFloodIsManyNewJobsThatAreMostOfTheList() {
        assertThat(BoardDiffer.isFlood(150, 160)).isTrue();
        assertThat(BoardDiffer.isFlood(100, 120)).as("exactly the threshold").isFalse();
        assertThat(BoardDiffer.isFlood(150, 400)).as("a busy board growing").isFalse();
        assertThat(BoardDiffer.isFlood(30, 30)).as("a small board's normal day").isFalse();
    }
}
