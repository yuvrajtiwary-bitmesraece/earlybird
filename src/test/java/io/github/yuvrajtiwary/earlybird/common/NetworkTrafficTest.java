package io.github.yuvrajtiwary.earlybird.common;

import static org.assertj.core.api.Assertions.assertThat;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.OptionalLong;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Issues #243 and #245: the container's own count of what it sent, and the data in it, which is what Render's bandwidth
 * bill follows.
 */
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

    /** {@code /sys/class/net} with eth0 an Ethernet interface (type 1) and nothing known about eth1. */
    private Path interfaces() throws IOException {
        Path sys = dir.resolve("sys");
        Files.createDirectories(sys.resolve("eth0"));
        Files.writeString(sys.resolve("eth0").resolve("type"), "1\n");
        Files.createDirectories(sys.resolve("lo"));
        Files.writeString(sys.resolve("lo").resolve("type"), "772\n");
        return sys;
    }

    private NetworkTraffic traffic(String content) throws IOException {
        return new NetworkTraffic(file(content), interfaces());
    }

    @Test
    void sumsEveryInterfaceButLoopback() throws IOException {
        NetworkTraffic traffic = traffic(DEV);

        assertThat(traffic.sentBytes()).hasValue(3200);
        assertThat(traffic.sent()).get().extracting(NetworkTraffic.Sent::packets).isEqualTo(27L);
        assertThat(traffic.receivedBytes()).hasValue(1500);
    }

    /**
     * Issue #245: Render bills the data, not the headers of the packets that carry it. Each packet loses the least
     * headers it can have: IPv4 and TCP (40 bytes), and Ethernet (14) on an Ethernet interface; an interface of unknown
     * type keeps the Ethernet bytes, so nothing is taken off that might have been billed.
     */
    @Test
    void theDataIsTheBytesLessEachPacketsLeastHeaders() throws IOException {
        NetworkTraffic traffic = traffic(DEV);

        assertThat(traffic.sent()).contains(new NetworkTraffic.Sent(3200, 27, (2500 - 20 * 54) + (700 - 7 * 40)));
        assertThat(traffic(DEV.replace("2500      20", "100      20")).sent().orElseThrow().dataBytes())
                .as("never below nothing").isEqualTo(700 - 7 * 40);
    }

    /** No figure rather than a wrong one: Windows and macOS have no such file, and a format we don't know is skipped. */
    @Test
    void anUnreadableOrUnknownFileGivesNoFigure() throws IOException {
        assertThat(new NetworkTraffic(dir.resolve("missing"), dir).sentBytes()).isEmpty();
        assertThat(traffic("eth0: 1 2 3\n").sentBytes()).isEmpty();
        assertThat(traffic("eth0: a b c d e f g h i j\n").sent()).isEmpty();
        assertThat(traffic("eth0: 0 0 0 0 0 0 0 0 0 0\n").sentBytes()).as("zeros: no real counter").isEmpty();
        assertThat(traffic(DEV.lines().filter(l -> !l.contains("eth")).reduce("", (a, b) -> a + b + "\n"))
                .sent()).as("loopback only").isEmpty();
    }

    @Test
    void theCountersAreExportedOnlyWhereThereIsAFigure() throws IOException {
        SimpleMeterRegistry linux = new SimpleMeterRegistry();
        traffic(DEV).bindTo(linux);
        SimpleMeterRegistry windows = new SimpleMeterRegistry();
        new NetworkTraffic(dir.resolve("missing"), dir).bindTo(windows);

        assertThat(linux.get("earlybird.network.sent.bytes").functionCounter().count()).isEqualTo(3200);
        assertThat(linux.get("earlybird.network.sent.packets").functionCounter().count()).isEqualTo(27);
        assertThat(linux.get("earlybird.network.sent.data.bytes").functionCounter().count()).isEqualTo(1840);
        assertThat(linux.get("earlybird.network.received.bytes").functionCounter().count()).isEqualTo(1500);
        assertThat(windows.getMeters()).isEmpty();
    }

    @Test
    void theDefaultIsTheProcessesOwnNetworkNamespace() {
        OptionalLong sent = new NetworkTraffic().sentBytes(); // a figure on Linux (CI), none elsewhere
        assertThat(sent.isEmpty() || sent.getAsLong() >= 0).isTrue();
    }
}
