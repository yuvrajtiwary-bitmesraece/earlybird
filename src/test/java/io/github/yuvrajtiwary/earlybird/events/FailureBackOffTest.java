package io.github.yuvrajtiwary.earlybird.events;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.SQLTransientConnectionException;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.CannotGetJdbcConnectionException;
import org.springframework.kafka.listener.ListenerExecutionFailedException;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.util.backoff.BackOff;
import org.springframework.util.backoff.BackOffExecution;

class FailureBackOffTest {

    private final FailureBackOff backOff = new FailureBackOff(List.of(Duration.ofSeconds(1), Duration.ofSeconds(5),
            Duration.ofSeconds(30)));

    /** Issue #209: a database that can't be reached is waited out, about half an hour, before the dead letter. */
    @Test
    void aDatabaseThatCannotBeReachedIsWaitedOut() {
        var failure = new ListenerExecutionFailedException("listener failed",
                new CannotGetJdbcConnectionException("Failed to obtain JDBC Connection",
                        new SQLTransientConnectionException("HikariPool-1 - Connection is not available")));

        assertThat(totalWait(backOff.forFailure(failure)))
                .isGreaterThan(Duration.ofMinutes(29))
                .isLessThanOrEqualTo(FailureBackOff.OUTAGE_PATIENCE);
    }

    /** A transaction that can't begin only says so through its cause: Hikari's transient connection error. */
    @Test
    void aTransactionThatCannotBeginIsAnOutageToo() {
        var failure = new CannotCreateTransactionException("Could not open JDBC Connection for transaction",
                new SQLTransientConnectionException("Connection is not available, request timed out after 30000ms"));

        assertThat(FailureBackOff.isDatabaseOutage(failure)).isTrue();
    }

    @Test
    void anyOtherFailureKeepsTheSpecsThreeRetries() {
        var bug = new ListenerExecutionFailedException("listener failed", new IllegalStateException("a bug"));
        var badRow = new DataIntegrityViolationException("duplicate key");

        assertThat(totalWait(backOff.forFailure(bug))).isEqualTo(Duration.ofSeconds(36));
        assertThat(totalWait(backOff.forFailure(badRow))).isEqualTo(Duration.ofSeconds(36));
        assertThat(backOff.forFailure(bug)).isSameAs(backOff.usual());
    }

    private static Duration totalWait(BackOff backOff) {
        BackOffExecution attempts = backOff.start();
        long total = 0;
        for (long wait = attempts.nextBackOff(); wait != BackOffExecution.STOP; wait = attempts.nextBackOff()) {
            total += wait;
        }
        return Duration.ofMillis(total);
    }
}
