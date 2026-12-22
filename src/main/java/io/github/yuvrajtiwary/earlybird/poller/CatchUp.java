package io.github.yuvrajtiwary.earlybird.poller;

import io.github.yuvrajtiwary.earlybird.common.Cities;
import io.github.yuvrajtiwary.earlybird.persistence.Board;
import io.github.yuvrajtiwary.earlybird.persistence.BoardRepository;
import io.github.yuvrajtiwary.earlybird.persistence.PostingRepository;
import io.github.yuvrajtiwary.earlybird.persistence.PostingRepository.CatchUpCandidate;
import io.github.yuvrajtiwary.earlybird.sources.JobSource.FetchResult;
import io.github.yuvrajtiwary.earlybird.sources.JobSources;
import io.github.yuvrajtiwary.earlybird.sources.SourceException;
import io.github.yuvrajtiwary.earlybird.sources.SourceJob;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.DoubleSupplier;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Nightly catch-up (issue #14). Jobs already open on a board's first check are stored but, unless published in the
 * 48 hours before it, never tagged, so they can't match anyone. Catch-up fetches descriptions for the open ones
 * located in India, newest first, and stores them. The tagging worker then tags them after any live jobs.
 *
 * <p>They never become instant or digest alerts (see {@code Matcher}); they feed recent matches and /jobs.
 * {@link #MAX_PER_RUN} keeps the Gemini cost to about 134 calls a night, leaving most of the daily budget for
 * live jobs and resumes. Issue #243: while the month's bandwidth is short, fewer (at least {@link #MIN_PER_RUN}): a
 * Workday, Oracle or Eightfold job costs a call of its own, and these jobs feed /jobs, not alerts.
 */
public class CatchUp {

    private static final Logger log = LoggerFactory.getLogger(CatchUp.class);

    static final int MAX_PER_RUN = 2000;
    static final int MIN_PER_RUN = 200;
    /** Older dated jobs are left alone: anything posted over a month ago is likely filled or stale. */
    static final Duration MAX_AGE = Duration.ofDays(30);
    /**
     * A location naming India, a major Indian city, or remote India. A Postgres regex, matched case-insensitively
     * ({@code ~*}); {@link #isIndian} applies the same pattern in Java.
     *
     * <p>Names must be whole words, so "Indiana" and "Indianapolis" don't count (issue #24). Postgres spells word
     * boundaries {@code \m}/{@code \M} and Java {@code \b}, so the pattern asks for a non-letter or the start/end
     * of the text instead, which both understand. The class names both cases so it doesn't depend on how each engine
     * folds case in a negated class.
     *
     * <p>The city names come from {@link Cities#names()}, the list the tagger and matcher use, so a city one of them
     * knows is never missed by the other (issue #33). They are joined as they are, not with {@code Pattern.quote}:
     * its {@code \Q...\E} means nothing to Postgres. That is safe only while every name is letters and spaces.
     */
    public static final String INDIA_LOCATION = "(^|[^a-zA-Z])"
            + "(india|" + String.join("|", Cities.names()) + ")"
            + "([^a-zA-Z]|$)";

    private static final java.util.regex.Pattern INDIA =
            java.util.regex.Pattern.compile(INDIA_LOCATION, java.util.regex.Pattern.CASE_INSENSITIVE);

    /** Jobs described one call each (Workday) per board and night, so one large site can't take the whole night. */
    static final int MAX_DESCRIBED_PER_BOARD = 100;

    public record Result(int candidates, int boards, int described, int boardsFailed) {}

    private final PostingRepository postings;
    private final BoardRepository boards;
    private final JobSources sources;
    private final Clock clock;
    private final DoubleSupplier bandwidthShare;

    public CatchUp(PostingRepository postings, BoardRepository boards, JobSources sources, Clock clock) {
        this(postings, boards, sources, clock, () -> 1);
    }

    /**
     * @param bandwidthShare how much of a full night's catch-up the month's bandwidth allows, 0 to 1 (issue #243;
     *                       {@link EgressGovernor#share()})
     */
    public CatchUp(PostingRepository postings, BoardRepository boards, JobSources sources, Clock clock,
            DoubleSupplier bandwidthShare) {
        this.postings = postings;
        this.boards = boards;
        this.sources = sources;
        this.clock = clock;
        this.bandwidthShare = bandwidthShare;
    }

    /**
     * Candidates one night takes: {@link #MAX_PER_RUN} scaled by the bandwidth share, at least {@link #MIN_PER_RUN};
     * none at a share of 0, when the month's bandwidth is all but used.
     */
    static int limit(double share) {
        if (Double.isNaN(share)) {
            return MAX_PER_RUN;
        }
        if (share <= 0) {
            return 0;
        }
        return (int) Math.max(MIN_PER_RUN, Math.round(MAX_PER_RUN * Math.min(1, share)));
    }

    public static boolean isIndian(String location) {
        return location != null && INDIA.matcher(location).find();
    }

    public Result run() {
        Instant now = clock.instant();
        int limit = limit(bandwidthShare.getAsDouble());
        if (limit == 0) {
            log.info("Catch-up skipped: the month's bandwidth is all but used");
            return new Result(0, 0, 0, 0);
        }
        List<CatchUpCandidate> candidates = postings.catchUpCandidates(INDIA_LOCATION, now.minus(MAX_AGE), limit);
        Map<Long, List<CatchUpCandidate>> byBoard = candidates.stream()
                .collect(Collectors.groupingBy(CatchUpCandidate::boardId));
        int described = 0, failed = 0;
        for (var entry : byBoard.entrySet()) {
            Optional<Board> board = boards.findById(entry.getKey());
            if (board.isEmpty() || !board.get().enabled()) {
                continue;
            }
            try {
                described += describe(board.get(), entry.getValue(), now);
            } catch (SourceException e) {
                failed++; // the board's own checks report its health; catch-up just tries again tomorrow
                log.info("Catch-up skipped board {}: {}", board.get().id(), e.getMessage());
            }
        }
        var result = new Result(candidates.size(), byBoard.size(), described, failed);
        log.info("Catch-up: {}", result);
        return result;
    }

    /**
     * One list call with descriptions per board (Greenhouse content=true; Lever, Ashby and Keka list them anyway).
     * Workday, Oracle and Eightfold list none, and describe a job from its link, one call each (issue #110), so the
     * wanted jobs are described from what was stored, without listing the board (issue #241): the full list was up
     * to 50 pages, which Workday's rate limit answered with 429s, and listing a Workday board that way also dropped
     * the place where a list cut short by a 429 was to go on.
     */
    private int describe(Board board, List<CatchUpCandidate> wanted, Instant now) {
        var source = sources.get(board.source());
        List<SourceJob> jobs;
        if (source.describesFromLinks()) {
            jobs = source.describe(board.token(), wanted.stream().limit(MAX_DESCRIBED_PER_BOARD)
                    .map(c -> new SourceJob(c.externalId(), c.title(), c.url(), c.locationRaw(), List.of(), null, null))
                    .toList());
        } else if (source.fetch(board.token(), null, true) instanceof FetchResult.Jobs listed) {
            Set<String> wantedIds = new HashSet<>();
            wanted.forEach(c -> wantedIds.add(c.externalId()));
            jobs = listed.jobs();
            List<SourceJob> undescribed = jobs.stream()
                    .filter(j -> wantedIds.contains(j.externalId())
                            && (j.description() == null || j.description().isBlank()))
                    .limit(MAX_DESCRIBED_PER_BOARD)
                    .toList();
            if (!undescribed.isEmpty()) {
                jobs = new ArrayList<>(jobs);
                jobs.addAll(source.describe(board.token(), undescribed));
            }
        } else {
            return 0;
        }
        Map<String, String> descriptions = new HashMap<>();
        for (SourceJob job : jobs) {
            if (job.description() != null && !job.description().isBlank()) {
                descriptions.put(job.externalId(), job.description());
            }
        }
        int described = 0;
        for (CatchUpCandidate c : wanted) {
            String description = descriptions.get(c.externalId());
            if (description != null && postings.fillCatchUpDescription(c.postingId(), description, now)) {
                described++;
            }
        }
        return described;
    }
}
