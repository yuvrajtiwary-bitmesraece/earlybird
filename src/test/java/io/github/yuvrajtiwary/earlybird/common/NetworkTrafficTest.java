package io.github.yuvrajtiwary.earlybird.common;

import static org.assertj.core.api.Assertions.assertThat;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.OptionalLong;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Issue #243: the container's own count of the bytes it sent, which Render's bandwidth bill follows. */
class NetworkTrafficTest {

    /** What Linux shows in /proc/self/net/dev: two header lines, then one line per interface. */
    private static final String DEV = """
            Inter-|   Receive                                                |  Transmit
             face |bytes    packets errs drop fifo frame compressed multicast|bytes    packets errs drop fifo colls carrier compressed
                lo:    9000      90    0    0    0     0          0         0     9000      90    0    0    0     0       0          0
              eth0:    1000      10    0    0    0     0          0         0     2500      20    0    0    0     0       0          0
              eth1:500 5 0 0 0 0 0 0 700 7 0 0 0 0 0 0
            """;

    @TempDir
    Path dir;

    private Path file(String content) throws IOException {
        return Files.writeString(dir.resolve("dev"), content);
    }

    @Test
    void sumsEveryInterfaceButLoopback() throws IOException {
        NetworkTraffic traffic = new NetworkTraffic(file(DEV));

        assertThat(traffic.sentBytes()).hasValue(3200);
        assertThat(traffic.receivedBytes()).hasValue(1500);
    }

    /** No figure rather than a wrong one: Windows and macOS have no such file, and a format we don't know is skipped. */
    @Test
    void anUnreadableOrUnknownFileGivesNoFigure() throws IOException {
        assertThat(new NetworkTraffic(dir.resolve("missing")).sentBytes()).isEmpty();
        assertThat(NetworkTraffic.total(file("eth0: 1 2 3\n"), true)).isEmpty();
        assertThat(NetworkTraffic.total(file("eth0: a b c d e f g h i j\n"), true)).isEmpty();
        assertThat(NetworkTraffic.total(file("eth0: 0 0 0 0 0 0 0 0 0 0\n"), true)).as("zeros: no real counter")
                .isEmpty();
        assertThat(NetworkTraffic.total(file(DEV.lines().filter(l -> !l.contains("eth")).reduce("", (a, b) -> a + b
                + "\n")), true)).as("loopback only").isEmpty();
    }

    @Test
    void theCountersAreExportedOnlyWhereThereIsAFigure() throws IOException {
        SimpleMeterRegistry linux = new SimpleMeterRegistry();
        new NetworkTraffic(file(DEV)).bindTo(linux);
        SimpleMeterRegistry windows = new SimpleMeterRegistry();
        new NetworkTraffic(dir.resolve("missing")).bindTo(windows);

        assertThat(linux.get("earlybird.network.sent.bytes").functionCounter().count()).isEqualTo(3200);
        assertThat(linux.get("earlybird.network.received.bytes").functionCounter().count()).isEqualTo(1500);
        assertThat(windows.getMeters()).isEmpty();
    }

    @Test
    void theDefaultIsTheProcessesOwnNetworkNamespace() {
        OptionalLong sent = new NetworkTraffic().sentBytes(); // a figure on Linux (CI), none elsewhere
        assertThat(sent.isEmpty() || sent.getAsLong() >= 0).isTrue();
    }
}
