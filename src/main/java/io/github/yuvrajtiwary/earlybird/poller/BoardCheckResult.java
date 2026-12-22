package io.github.yuvrajtiwary.earlybird.poller;

import io.github.yuvrajtiwary.earlybird.persistence.Board;
import io.github.yuvrajtiwary.earlybird.persistence.Source;
import java.util.Locale;

/** What happened to one board in one tick. */
public record BoardCheckResult(
        long boardId, Source source, Outcome outcome, int jobs, int newPostings, int closedPostings, String error) {

    public enum Outcome {
        /** Full response, applied. */
        UPDATED,
        /** 304: nothing changed. */
        NOT_MODIFIED,
        /** A full list, the same one as last time, with nothing to store (issue #222). */
        UNCHANGED,
        /** 0 jobs from a board that had many; ignored this time, counted as a failure. */
        SUSPICIOUS_EMPTY,
        /** Couldn't read the board. */
        FAILED,
        /** Not checked: its source is pausing after a 429 (issue #124). Rescheduled, not counted as a failure. */
        DEFERRED;

        /** Metric tag value. */
        public String tag() {
            return name().toLowerCase(Locale.ROOT);
        }
    }

    public boolean failed() {
        return outcome == Outcome.FAILED || outcome == Outcome.SUSPICIOUS_EMPTY;
    }

    static BoardCheckResult updated(Board board, int jobs, int newPostings, int closedPostings) {
        return new BoardCheckResult(board.id(), board.source(), Outcome.UPDATED, jobs, newPostings, closedPostings, null);
    }

    static BoardCheckResult unchanged(Board board, int jobs) {
        return new BoardCheckResult(board.id(), board.source(), Outcome.UNCHANGED, jobs, 0, 0, null);
    }

    static BoardCheckResult notModified(Board board) {
        return notModified(board, 0);
    }

    /** A 304 can still close jobs the previous list had already left out (issue #201). */
    static BoardCheckResult notModified(Board board, int closedPostings) {
        return new BoardCheckResult(board.id(), board.source(), Outcome.NOT_MODIFIED, 0, 0, closedPostings, null);
    }

    static BoardCheckResult suspiciousEmpty(Board board, String error) {
        return new BoardCheckResult(board.id(), board.source(), Outcome.SUSPICIOUS_EMPTY, 0, 0, 0, error);
    }

    static BoardCheckResult failed(Board board, String error) {
        return new BoardCheckResult(board.id(), board.source(), Outcome.FAILED, 0, 0, 0, error);
    }

    static BoardCheckResult deferred(Board board, String why) {
        return new BoardCheckResult(board.id(), board.source(), Outcome.DEFERRED, 0, 0, 0, why);
    }
}
