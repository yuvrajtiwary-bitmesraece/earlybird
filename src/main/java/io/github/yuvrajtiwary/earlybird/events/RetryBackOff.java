package io.github.yuvrajtiwary.earlybird.events;

import java.time.Duration;
import java.util.Iterator;
import java.util.List;
import org.springframework.util.backoff.BackOff;
import org.springframework.util.backoff.BackOffExecution;

/**
 * Waits a fixed list of intervals between attempts, then stops. The spec's (1 s, 5 s, 30 s) means 4 attempts in
 * all; neither a fixed nor an exponential back-off gives that sequence. A short first wait rides out a blip, the
 * last gives a restarting database or a Telegram 5xx half a minute.
 *
 * <p>With a patience longer than the list, the last interval repeats until the waits would add up to more than
 * the patience: how a database outage is waited out (issue #209).
 */
final class RetryBackOff implements BackOff {

    private final List<Duration> waits;
    private final Duration patience;

    RetryBackOff(List<Duration> waits) {
        this(waits, Duration.ZERO);
    }

    RetryBackOff(List<Duration> waits, Duration patience) {
        this.waits = List.copyOf(waits);
        this.patience = patience;
    }

    @Override
    public BackOffExecution start() {
        Iterator<Duration> next = waits.iterator();
        long repeat = waits.isEmpty() ? 0 : waits.getLast().toMillis();
        long[] waited = {0};
        return () -> {
            long wait;
            if (next.hasNext()) {
                wait = next.next().toMillis();
            } else if (repeat > 0 && waited[0] + repeat <= patience.toMillis()) {
                wait = repeat;
            } else {
                return BackOffExecution.STOP;
            }
            waited[0] += wait;
            return wait;
        };
    }

    @Override
    public String toString() {
        return "RetryBackOff" + waits + (patience.isZero() ? "" : " for up to " + patience);
    }
}
