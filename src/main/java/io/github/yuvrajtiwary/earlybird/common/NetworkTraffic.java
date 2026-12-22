package io.github.yuvrajtiwary.earlybird.common;

import io.micrometer.core.instrument.FunctionCounter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.binder.MeterBinder;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.OptionalLong;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * The bytes this container has sent and received since it started, read from {@code /proc/self/net/dev} on Linux
 * (issue #243). Render's free plan includes 5 GB of outbound traffic a month: everything sent to the internet counts,
 * the job boards' requests as much as the answers to website visitors. The kernel counts each of them, so this is
 * the number that bill follows, available minutes after a change instead of an hour and a half later on Render's
 * graph.
 *
 * <p>Exported as {@code earlybird.network.sent.bytes} and {@code earlybird.network.received.bytes}. The loopback
 * interface is left out. Where the file doesn't exist (Windows, macOS), there is no figure.
 */
@Component
public class NetworkTraffic implements MeterBinder {

    private final Path devFile;

    @Autowired // the other constructor is for tests
    public NetworkTraffic() {
        this(Path.of("/proc/self/net/dev"));
    }

    public NetworkTraffic(Path devFile) {
        this.devFile = devFile;
    }

    /** Bytes sent on every interface but loopback since the container started, or empty if unknown. */
    public OptionalLong sentBytes() {
        return total(devFile, true);
    }

    /** Bytes received likewise. */
    public OptionalLong receivedBytes() {
        return total(devFile, false);
    }

    @Override
    public void bindTo(MeterRegistry registry) {
        if (sentBytes().isEmpty()) {
            return; // not Linux: no counters rather than zeros that look real
        }
        FunctionCounter.builder("earlybird.network.sent.bytes", this, t -> t.sentBytes().orElse(0))
                .baseUnit("bytes")
                .description("Bytes this container sent, all interfaces but loopback (Render bills these)")
                .register(registry);
        FunctionCounter.builder("earlybird.network.received.bytes", this, t -> t.receivedBytes().orElse(0))
                .baseUnit("bytes")
                .description("Bytes this container received, all interfaces but loopback")
                .register(registry);
    }

    /**
     * Sums one column of {@code /proc/net/dev}. After the two header lines, each line is
     * {@code "  eth0: rxBytes rxPackets ... (8 receive fields) txBytes txPackets ..."}.
     */
    static OptionalLong total(Path devFile, boolean sent) {
        try {
            long total = 0;
            boolean any = false;
            for (String line : Files.readAllLines(devFile)) {
                int colon = line.indexOf(':');
                if (colon < 0) {
                    continue; // a header line
                }
                String name = line.substring(0, colon).strip();
                if (name.equals("lo")) {
                    continue;
                }
                String[] fields = line.substring(colon + 1).strip().split("\\s+");
                if (fields.length < 9) {
                    return OptionalLong.empty();
                }
                total += Long.parseLong(fields[sent ? 8 : 0]);
                any = true;
            }
            // A container always sends something (the database, Kafka) before anyone asks: zeros mean no real counter.
            return any && total > 0 ? OptionalLong.of(total) : OptionalLong.empty();
        } catch (IOException | RuntimeException e) {
            return OptionalLong.empty(); // not Linux, or a format we don't know: no figure rather than a wrong one
        }
    }
}
