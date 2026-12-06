package io.github.yuvrajtiwary.earlybird.enrich;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.github.yuvrajtiwary.earlybird.common.Ids;
import io.github.yuvrajtiwary.earlybird.events.EventBus;
import io.github.yuvrajtiwary.earlybird.ops.AdminNotifier;
import io.github.yuvrajtiwary.earlybird.persistence.Posting;
import io.github.yuvrajtiwary.earlybird.persistence.PostingRepository;
import io.github.yuvrajtiwary.earlybird.persistence.PostingTags;
import io.github.yuvrajtiwary.earlybird.persistence.PostingTags.Tagger;
import io.github.yuvrajtiwary.earlybird.persistence.PostingTagsRepository;
import io.github.yuvrajtiwary.earlybird.persistence.Source;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;
import java.util.stream.IntStream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.TransactionTemplate;

/** Issue #116: how the worker spends Gemini calls. */
class TaggingWorkerTest {

    private static final Instant NOW = Instant.parse("2026-12-02T06:00:00Z");

    private final PostingRepository postings = mock(PostingRepository.class);
    private final PostingTagsRepository tags = mock(PostingTagsRepository.class);
    private final TransactionTemplate transaction = mock(TransactionTemplate.class);
    private final JobTagger gemini = mock(JobTagger.class);
    private final FallbackTagger fallback = new FallbackTagger(SkillVocabulary.fromClasspath());
    private final GeminiBudget budget = mock(GeminiBudget.class);
    private final EventBus bus = mock(EventBus.class);
    private final AdminNotifier admin = mock(AdminNotifier.class);
    private final SimpleMeterRegistry meters = new SimpleMeterRegistry();
    private final TaggingWorker worker = new TaggingWorker(postings, tags, transaction, gemini, fallback, budget, bus,
            mock(HiringRanking.class), admin, Clock.fixed(NOW, ZoneOffset.UTC), meters, false);

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        doAnswer(call -> {
            call.<Consumer<TransactionStatus>>getArgument(0).accept(null);
            return null;
        }).when(transaction).executeWithoutResult(any());
        when(bus.publish(any(), any(), any())).thenReturn(CompletableFuture.completedFuture(null));
        when(gemini.tag(anyList())).thenAnswer(call -> answerAll(call.getArgument(0)));
        when(budget.remainingToday()).thenReturn(400); // a fresh day, unless a test says otherwise
    }

    /** Gemini answers for every posting it's asked about. */
    private Map<UUID, PostingTags> answerAll(List<Posting> asked) {
        Map<UUID, PostingTags> answer = new HashMap<>();
        for (Posting p : asked) {
            PostingTags t = fallback.tag(p, NOW);
            answer.put(p.id(), new PostingTags(t.postingId(), t.roleCategory(), t.seniority(), t.minYears(),
                    t.maxYears(), t.fresherFriendly(), t.employmentType(), t.workMode(), t.remoteScope(), t.cities(),
                    t.countries(), t.skills(), "summary", Tagger.GEMINI, "model", NOW));
        }
        return answer;
    }

    private static Posting posting(String title, String location, Instant firstSeen) {
        return new Posting(Ids.newId(), 1, Source.GREENHOUSE, "1", "https://x", title, "Acme", location, List.of(),
                null, firstSeen, firstSeen, 0, null, "h", "text", false, null, false);
    }

    private Map<UUID, Tagger> savedTaggers() {
        ArgumentCaptor<PostingTags> saved = ArgumentCaptor.forClass(PostingTags.class);
        verify(tags, org.mockito.Mockito.atLeastOnce()).upsert(saved.capture());
        Map<UUID, Tagger> taggers = new HashMap<>();
        saved.getAllValues().forEach(t -> taggers.put(t.postingId(), t.tagger()));
        return taggers;
    }

    @Test
    void onlyPostingsThatCouldReachAUserGoToGemini() {
        Posting sde = posting("Software Engineer", "Bengaluru, India", NOW);
        Posting abroad = posting("Software Engineer", "Seattle, WA", NOW);
        Posting senior = posting("Senior Software Engineer", "Remote", NOW);
        Posting sales = posting("Account Executive", "Mumbai, India", NOW);

        worker.tagBatch(List.of(sde, abroad, senior, sales));

        verify(gemini).tag(List.of(sde));
        assertThat(savedTaggers()).containsEntry(sde.id(), Tagger.GEMINI).containsEntry(abroad.id(), Tagger.FALLBACK)
                .containsEntry(senior.id(), Tagger.FALLBACK).containsEntry(sales.id(), Tagger.FALLBACK);
        assertThat(meters.counter("earlybird.gemini.skipped", "reason", "screened").count()).isEqualTo(3);
        verify(budget).remainingToday(); // once per claim, however many it asks about
    }

    @Test
    void nothingWorthAskingAboutNeedsNoBudgetLookup() {
        worker.tagBatch(List.of(posting("Account Executive", "Mumbai, India", NOW)));

        verify(budget, never()).remainingToday();
        verify(gemini, never()).tag(anyList());
    }

    /** Issue #129: resumes share the budget, and a new user's resume matters more than one more Gemini tag. */
    @Test
    void theDaysLastCallsAreLeftForResumes() {
        Posting fresh = posting("Software Engineer", "Pune", NOW);

        when(budget.remainingToday()).thenReturn(TaggingWorker.RESUME_RESERVE);
        worker.tagBatch(List.of(fresh));
        verify(gemini, never()).tag(anyList());
        assertThat(savedTaggers()).containsEntry(fresh.id(), Tagger.FALLBACK);
        assertThat(meters.counter("earlybird.gemini.skipped", "reason", "resumes").count()).isEqualTo(1);

        when(budget.remainingToday()).thenReturn(TaggingWorker.RESUME_RESERVE + 1);
        worker.tagBatch(List.of(fresh));
        verify(gemini).tag(List.of(fresh));
    }

    /** Issue #205: a claim of several calls stops at the reserve, not only when it would start below it. */
    @Test
    void aClaimOfSeveralCallsStopsAtTheResumesReserve() {
        List<Posting> claimed = IntStream.range(0, TaggingWorker.BATCH * 3)
                .mapToObj(i -> posting("Backend Engineer", "Pune", NOW)).toList();
        when(budget.remainingToday()).thenReturn(TaggingWorker.RESUME_RESERVE + 1, TaggingWorker.RESUME_RESERVE);

        worker.tagBatch(claimed);

        verify(gemini, times(1)).tag(anyList()); // the first call only; the reserve is reached before the second
        assertThat(meters.counter("earlybird.gemini.skipped", "reason", "resumes").count())
                .isEqualTo(TaggingWorker.BATCH * 2);
    }

    @Test
    @SuppressWarnings("unchecked")
    void askedPostingsGoInFullCallsOfFifteen() {
        List<Posting> claimed = IntStream.range(0, TaggingWorker.CLAIM)
                .mapToObj(i -> posting(i % 9 == 0 ? "Account Executive" : "Backend Engineer", "Pune", NOW)).toList();

        worker.tagBatch(claimed);

        ArgumentCaptor<List<Posting>> calls = ArgumentCaptor.forClass(List.class);
        verify(gemini, times(3)).tag(calls.capture());
        assertThat(calls.getAllValues()).extracting(List::size).containsExactly(15, 15, 10);
    }

    @Test
    void olderPostingsLeaveTheLastHundredCallsToNewJobs() {
        Posting fresh = posting("Software Engineer", "Pune", NOW.minus(Duration.ofMinutes(5)));
        Posting old = posting("Software Engineer", "Pune", NOW.minus(Duration.ofDays(3)));

        when(budget.remainingToday()).thenReturn(TagTriage.BACKLOG_RESERVE);
        worker.tagBatch(List.of(fresh, old));
        verify(gemini).tag(List.of(fresh));
        assertThat(meters.counter("earlybird.gemini.skipped", "reason", "reserve").count()).isEqualTo(1);

        when(budget.remainingToday()).thenReturn(TagTriage.BACKLOG_RESERVE + 1);
        worker.tagBatch(List.of(fresh, old));
        verify(gemini).tag(List.of(fresh, old));
    }

    @Test
    void aSpentBudgetStopsTheCallsAndSaysWhenItResets() {
        when(gemini.tag(anyList())).thenThrow(new GeminiException(GeminiException.Kind.BUDGET_EXHAUSTED, "used up"));
        when(budget.nextReset()).thenReturn(Instant.parse("2026-12-02T08:00:00Z"));
        List<Posting> claimed = IntStream.range(0, 20).mapToObj(i -> posting("Backend Engineer", "Pune", NOW)).toList();

        worker.tagBatch(claimed);

        verify(gemini, times(1)).tag(anyList());
        verify(admin).notifyOncePerDay(eq("gemini-budget"), contains("resets at 13:30 IST, and alerts carry on"));
        assertThat(savedTaggers()).hasSize(20).containsOnlyKeys(claimed.stream().map(Posting::id).toList())
                .allSatisfy((id, tagger) -> assertThat(tagger).isEqualTo(Tagger.FALLBACK));
    }
}
