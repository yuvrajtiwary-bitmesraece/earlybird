package io.github.yuvrajtiwary.earlybird.events;

import java.sql.SQLRecoverableException;
import java.sql.SQLTransientException;
import java.time.Duration;
import java.util.List;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.RecoverableDataAccessException;
import org.springframework.dao.TransientDataAccessException;
import org.springframework.util.backoff.BackOff;

/**
 * Picks how a failed event is retried (issue #209). Usually the spec's waits, then the dead-letter topic. But when
 * the database is unreachable or briefly overloaded the event itself is fine, and nothing can be handled until the
 * database is back: the last wait repeats for up to {@link #OUTAGE_PATIENCE}, so a database restart doesn't
 * dead-letter (and lose the alerts of) every event that arrived meanwhile. Holding the partition costs nothing then,
 * and keeps the order.
 */
final class FailureBackOff {

    static final Duration OUTAGE_PATIENCE = Duration.ofMinutes(30);

    private final BackOff usual;
    private final BackOff outage;

    FailureBackOff(List<Duration> waits) {
        this.usual = new RetryBackOff(waits);
        this.outage = new RetryBackOff(waits, OUTAGE_PATIENCE);
    }

    BackOff usual() {
        return usual;
    }

    /** The back-off for a failure; Spring Kafka asks again when a retried event fails differently. */
    BackOff forFailure(Exception failure) {
        return isDatabaseOutage(failure) ? outage : usual;
    }

    /** Whether the database being away caused this, anywhere down the cause chain (the listener wraps it). */
    static boolean isDatabaseOutage(Throwable failure) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause() == cause ? null : cause.getCause()) {
            if (cause instanceof TransientDataAccessException || cause instanceof DataAccessResourceFailureException
                    || cause instanceof RecoverableDataAccessException || cause instanceof SQLTransientException
                    || cause instanceof SQLRecoverableException) {
                return true;
            }
        }
        return false;
    }
}
