package io.github.yuvrajtiwary.earlybird.sources;

import io.github.yuvrajtiwary.earlybird.poller.CatchUp;
import io.github.yuvrajtiwary.earlybird.sources.JobSource.FetchResult;
import io.github.yuvrajtiwary.earlybird.sources.SeedBoards.SeedBoard;
import io.github.yuvrajtiwary.earlybird.sources.SourceException.Kind;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.regex.Pattern;

/**
 * Calls every seed board once and reports whether it works. Requests run on virtual threads, still limited
 * to 4 at a time per host by {@link SourceHttp}.
 */
public final class BoardValidator {

    public enum Status {
        /** Works and lists jobs. */
        OK,
        /** Works, but lists no jobs right now. The token is valid. */
        EMPTY,
        /** 404: wrong token, or the company left the platform. Drop it. */
        NOT_FOUND,
        /** Anything else (timeout, 5xx, bad JSON). Try again before dropping. */
        ERROR
    }

    public record Report(SeedBoard board, Status status, int jobs, int indiaOrRemoteJobs, long millis, String message) {
        public boolean validToken() {
            return status == Status.OK || status == Status.EMPTY;
        }
    }

    /**
     * Remote / worldwide as a whole word. India and cities come from {@link CatchUp#isIndian} so the validator
     * matches production (issue #171) and no longer treats the English word "in" or Indiana's "IN" as India.
     */
    private static final Pattern REMOTE_OR_WORLDWIDE = Pattern.compile(
            "(?<![a-z])(remote|anywhere|worldwide)(?![a-z])", Pattern.CASE_INSENSITIVE);

    static boolean indiaOrRemote(String location) {
        return CatchUp.isIndian(location)
                || (location != null && REMOTE_OR_WORLDWIDE.matcher(location).find());
    }

    private final JobSources sources;

    public BoardValidator(JobSources sources) {
        this.sources = sources;
    }

    public List<Report> validate(List<SeedBoard> boards) {
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<Report>> futures = boards.stream().map(b -> executor.submit(() -> check(b))).toList();
            return futures.stream().map(BoardValidator::join).toList();
        }
    }

    Report check(SeedBoard board) {
        long start = System.nanoTime();
        try {
            FetchResult result = sources.get(board.source()).fetch(board.token(), null, false);
            long millis = (System.nanoTime() - start) / 1_000_000;
            List<SourceJob> jobs = result instanceof FetchResult.Jobs j ? j.jobs() : List.of();
            int relevant = (int) jobs.stream()
                    .filter(j -> indiaOrRemote(j.locationRaw()))
                    .count();
            return new Report(board, jobs.isEmpty() ? Status.EMPTY : Status.OK, jobs.size(), relevant, millis, "");
        } catch (SourceException e) {
            long millis = (System.nanoTime() - start) / 1_000_000;
            Status status = e.kind() == Kind.NOT_FOUND ? Status.NOT_FOUND : Status.ERROR;
            return new Report(board, status, 0, 0, millis, e.getMessage());
        } catch (RuntimeException e) {
            // Issue #207: a source that throws (a parser bug) is that board's error, not the whole validation's: the
            // nightly maintenance re-validates every disabled board, and one such board used to abort it.
            long millis = (System.nanoTime() - start) / 1_000_000;
            return new Report(board, Status.ERROR, 0, 0, millis, "the check crashed: " + e.getClass().getSimpleName());
        }
    }

    private static Report join(Future<Report> future) {
        try {
            return future.get();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("interrupted", e);
        } catch (ExecutionException e) {
            throw new IllegalStateException(e.getCause());
        }
    }
}
