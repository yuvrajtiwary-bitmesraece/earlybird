package io.github.yuvrajtiwary.earlybird.poller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.github.yuvrajtiwary.earlybird.common.Cities;
import io.github.yuvrajtiwary.earlybird.persistence.Board;
import io.github.yuvrajtiwary.earlybird.persistence.BoardRepository;
import io.github.yuvrajtiwary.earlybird.persistence.PostingRepository;
import io.github.yuvrajtiwary.earlybird.persistence.PostingRepository.CatchUpCandidate;
import io.github.yuvrajtiwary.earlybird.persistence.Source;
import io.github.yuvrajtiwary.earlybird.sources.JobSource;
import io.github.yuvrajtiwary.earlybird.sources.JobSources;
import io.github.yuvrajtiwary.earlybird.sources.SourceException;
import io.github.yuvrajtiwary.earlybird.sources.SourceException.Kind;
import io.github.yuvrajtiwary.earlybird.sources.SourceJob;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class CatchUpTest {

    private static final Instant NOW = Instant.parse("2026-11-29T22:00:00Z");

    private final PostingRepository postings = mock(PostingRepository.class);
    private final BoardRepository boards = mock(BoardRepository.class);

    private static Board board(long id, String token, boolean enabled) {
        return new Board(id, Source.LEVER, token, "Co " + token, enabled, 180, NOW, NOW, NOW, 0, null, 3, NOW, 0, null);
    }

    private static SourceJob job(String id, String description) {
        return new SourceJob(id, "Engineer " + id, "https://jobs.example.com/" + id, "Pune, India", List.of(), null, description);
    }

    /** A stored job as catch-up reads it back: what its board listed, without a description. */
    private static CatchUpCandidate candidate(UUID postingId, long boardId, String externalId) {
        return new CatchUpCandidate(postingId, boardId, externalId, "Engineer " + externalId,
                "https://jobs.example.com/" + externalId, "Pune, India");
    }

    /** Every platform answers with these jobs (the boards here are all Lever), or fails if the token is "down". */
    private CatchUp catchUp(List<SourceJob> jobs) {
        return catchUp(jobs, 1);
    }

    private CatchUp catchUp(List<SourceJob> jobs, double bandwidthShare) {
        List<JobSource> all = java.util.Arrays.stream(Source.values()).<JobSource>map(source -> new JobSource() {
            @Override
            public Source source() {
                return source;
            }

            @Override
            public FetchResult fetch(String token, String etag, boolean withDescriptions) {
                if (token.equals("down")) {
                    throw new SourceException(Kind.SERVER_ERROR, 503, "503 from " + token);
                }
                assertThat(withDescriptions).isTrue();
                assertThat(etag).isNull(); // a full list, never a 304
                return new FetchResult.Jobs(jobs, null);
            }
        }).toList();
        return new CatchUp(postings, boards, new JobSources(all), Clock.fixed(NOW, ZoneOffset.UTC),
                () -> bandwidthShare);
    }

    /**
     * Issue #243: while the month's bandwidth is short, a night takes fewer jobs, at least 200; none when it's all
     * but used.
     */
    @Test
    void aNightTakesFewerJobsWhileTheMonthsBandwidthIsShort() {
        assertThat(CatchUp.limit(1)).isEqualTo(CatchUp.MAX_PER_RUN);
        assertThat(CatchUp.limit(3)).isEqualTo(CatchUp.MAX_PER_RUN);
        assertThat(CatchUp.limit(0.5)).isEqualTo(1000);
        assertThat(CatchUp.limit(0.02)).isEqualTo(CatchUp.MIN_PER_RUN);
        assertThat(CatchUp.limit(0)).isZero();
        assertThat(CatchUp.limit(Double.NaN)).isEqualTo(CatchUp.MAX_PER_RUN);

        assertThat(catchUp(List.of(), 0).run()).isEqualTo(new CatchUp.Result(0, 0, 0, 0));
        verify(postings, never()).catchUpCandidates(anyString(), any(), anyInt());
    }

    @Test
    void recognisesIndianLocations() {
        for (String yes : List.of("Bengaluru, Karnataka", "Bangalore", "Remote - India", "Gurugram, HR", "New Delhi",
                "Hyderabad / Pune", "MUMBAI", "Kochi, Kerala", "Thiruvananthapuram", "India", "Delhi-NCR",
                "Remote (India)")) {
            assertThat(CatchUp.isIndian(yes)).as(yes).isTrue();
        }
        for (String no : List.of("London", "Remote - US", "San Francisco, CA", "Singapore", "Indianapolis, IN",
                "Indiana, United States", "INDIANA")) {
            assertThat(CatchUp.isIndian(no)).as(no).isFalse();
        }
        assertThat(CatchUp.isIndian(null)).isFalse();
    }

    /** Issue #33: every city the tagger and matcher know counts as India here too, by any spelling it has. */
    @Test
    void everyCityTheTaggerKnowsCountsAsIndia() {
        assertThat(Cities.names()).isNotEmpty().allSatisfy(name -> {
            assertThat(CatchUp.isIndian(name)).as(name).isTrue();
            assertThat(CatchUp.isIndian(name.toUpperCase(java.util.Locale.ROOT) + ", India")).as(name).isTrue();
        });
        for (String yes : List.of("Lucknow, Uttar Pradesh", "Thane, Maharashtra", "Secunderabad", "Navi Mumbai",
                "Greater Noida", "Visakhapatnam", "Surat", "Ghaziabad", "Faridabad", "Mohali, Punjab", "Bombay",
                "Madras", "Calcutta")) {
            assertThat(CatchUp.isIndian(yes)).as(yes).isTrue();
        }
        // Still whole words: Thanet is in England, not Thane.
        assertThat(CatchUp.isIndian("Thanet, Kent")).isFalse();
    }

    /**
     * Issue #33: the names go into {@link CatchUp#INDIA_LOCATION} unquoted, because Postgres runs that pattern too
     * and has no {@code \Q...\E}. So each must be plain lower-case words: a name with a regex character in it would
     * change what the pattern matches.
     */
    @Test
    void cityNamesAreSafeToJoinIntoThePattern() {
        assertThat(Cities.names()).allSatisfy(name -> assertThat(name).matches("[a-z]+( [a-z]+)*"));
        assertThat(CatchUp.INDIA_LOCATION).contains("|lucknow|", "|new delhi|");
    }

    @Test
    void fillsDescriptionsForTheWantedJobsOnly() {
        UUID a = UUID.randomUUID(), b = UUID.randomUUID(), gone = UUID.randomUUID();
        when(postings.catchUpCandidates(eq(CatchUp.INDIA_LOCATION), eq(NOW.minus(CatchUp.MAX_AGE)), eq(CatchUp.MAX_PER_RUN)))
                .thenReturn(List.of(candidate(a, 1, "a"), candidate(b, 1, "b"),
                        candidate(gone, 1, "gone")));
        when(boards.findById(1)).thenReturn(Optional.of(board(1, "acme", true)));
        when(postings.fillCatchUpDescription(any(), anyString(), eq(NOW))).thenReturn(true);

        // "b" is listed without a description; "gone" isn't listed any more; "other" wasn't asked for.
        CatchUp.Result result = catchUp(List.of(job("a", "Java and SQL."), job("b", " "), job("other", "x"))).run();

        assertThat(result).isEqualTo(new CatchUp.Result(3, 1, 1, 0));
        verify(postings).fillCatchUpDescription(a, "Java and SQL.", NOW);
        verify(postings, never()).fillCatchUpDescription(eq(b), anyString(), any());
        verify(postings, never()).fillCatchUpDescription(eq(gone), anyString(), any());
    }

    @Test
    void aFailingOrDisabledBoardIsSkippedAndTheRestStillRun() {
        UUID a = UUID.randomUUID(), b = UUID.randomUUID(), c = UUID.randomUUID();
        when(postings.catchUpCandidates(anyString(), any(), anyInt())).thenReturn(List.of(
                candidate(a, 1, "a"), candidate(b, 2, "b"), candidate(c, 3, "c")));
        when(boards.findById(1)).thenReturn(Optional.of(board(1, "down", true)));
        when(boards.findById(2)).thenReturn(Optional.of(board(2, "off", false)));
        when(boards.findById(3)).thenReturn(Optional.of(board(3, "fine", true)));
        when(postings.fillCatchUpDescription(any(), anyString(), any())).thenReturn(true);

        CatchUp.Result result = catchUp(List.of(job("c", "Python."))).run();

        assertThat(result.described()).isEqualTo(1);
        assertThat(result.boardsFailed()).isEqualTo(1);
        verify(postings).fillCatchUpDescription(c, "Python.", NOW);
    }

    /**
     * Issue #241: a platform that describes a job from its link (Workday, Oracle, Eightfold) isn't listed again. Its
     * list carries no descriptions, so the stored jobs go straight to the detail calls, at most 100 a board.
     */
    @Test
    void jobsOfAPlatformDescribedFromLinksAreDescribedWithoutListingTheBoard() {
        List<CatchUpCandidate> wanted = new java.util.ArrayList<>();
        for (int i = 0; i < CatchUp.MAX_DESCRIBED_PER_BOARD + 5; i++) {
            wanted.add(candidate(UUID.randomUUID(), 1, "w" + i));
        }
        when(postings.catchUpCandidates(anyString(), any(), anyInt())).thenReturn(wanted);
        when(boards.findById(1)).thenReturn(Optional.of(new Board(1, Source.WORKDAY, "acme.wd1.Careers", "Acme", true,
                180, NOW, NOW, NOW, 0, null, 3, NOW, 0, null)));
        when(postings.fillCatchUpDescription(any(), anyString(), eq(NOW))).thenReturn(true);
        List<List<SourceJob>> asked = new java.util.ArrayList<>();
        JobSource workday = new JobSource() {
            @Override
            public Source source() {
                return Source.WORKDAY;
            }

            @Override
            public FetchResult fetch(String token, String etag, boolean withDescriptions) {
                throw new AssertionError("listed " + token + " again");
            }

            @Override
            public List<SourceJob> describe(String token, List<SourceJob> jobs) {
                asked.add(jobs);
                // The first is gone by now and left out; the rest are described.
                return jobs.stream().skip(1).map(j -> j.withDetails("About " + j.title() + ".", List.of())).toList();
            }

            @Override
            public boolean describesFromLinks() {
                return true;
            }
        };

        List<JobSource> all = new java.util.ArrayList<>(List.of(workday));
        for (Source other : Source.values()) {
            if (other != Source.WORKDAY) {
                all.add(new JobSource() {
                    @Override
                    public Source source() {
                        return other;
                    }

                    @Override
                    public FetchResult fetch(String token, String etag, boolean withDescriptions) {
                        throw new AssertionError("no " + other + " board here");
                    }
                });
            }
        }

        CatchUp.Result result = new CatchUp(postings, boards, new JobSources(all), Clock.fixed(NOW, ZoneOffset.UTC)).run();

        assertThat(asked).hasSize(1);
        assertThat(asked.getFirst()).hasSize(CatchUp.MAX_DESCRIBED_PER_BOARD);
        SourceJob first = asked.getFirst().getFirst();
        assertThat(first.externalId()).isEqualTo("w0");
        assertThat(first.url()).isEqualTo("https://jobs.example.com/w0");
        assertThat(first.locationRaw()).isEqualTo("Pune, India");
        assertThat(first.description()).isNull();
        assertThat(result.described()).isEqualTo(CatchUp.MAX_DESCRIBED_PER_BOARD - 1);
        verify(postings).fillCatchUpDescription(wanted.get(1).postingId(), "About Engineer w1.", NOW);
        verify(postings, never()).fillCatchUpDescription(eq(wanted.getFirst().postingId()), anyString(), any());
    }
}
