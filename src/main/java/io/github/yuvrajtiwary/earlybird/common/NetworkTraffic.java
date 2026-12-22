package io.github.yuvrajtiwary.earlybird.common;

import io.micrometer.core.instrument.FunctionCounter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.binder.MeterBinder;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * What this container has sent and received since it started, read from {@code /proc/self/net/dev} on Linux (issue
 * #243), available minutes after a change instead of an hour and a half later on Render's graph. Render's free plan
 * includes 5 GB of outbound traffic a month; the job boards' requests count as much as the answers to website
 * visitors.
 *
 * <p>Issue #245: Render bills the data, not the packets around it. On 2026-12-22 its graph showed 1.32 MB for an hour
 * in which the kernel counted 2.40 MB sent: about 12,000 packets, many of them acknowledgements of downloads that carry
 * no data at all, each with ~66 bytes of Ethernet, IP and TCP headers, plus the answers to Render's own health checks
 * ({@link ProbeTraffic}). So {@link #sent} takes the headers off: for every packet the least it can carry,
 * {@value #IP_TCP_HEADER_BYTES} bytes of IPv4 and TCP headers without options, plus the Ethernet header on interfaces
 * that have one. Real packets usually carry more (TCP timestamps add 12 bytes), so the figure stays at or above what
 * Render bills.
 *
 * <p>Exported as {@code earlybird.network.sent.bytes}, {@code earlybird.network.sent.packets},
 * {@code earlybird.network.sent.data.bytes} and {@code earlybird.network.received.bytes}. The loopback interface is
 * left out. Where the file doesn't exist (Windows, macOS), there is no figure.
 */
@Component
public class NetworkTraffic implements MeterBinder {

    /** IPv4 (20 bytes) and TCP (20) headers without options: the least a sent packet carries besides its data. */
    static final int IP_TCP_HEADER_BYTES = 40;
    /** An Ethernet frame's header, on interfaces of type 1 (ARPHRD_ETHER), such as a container's veth. */
    static final int ETHERNET_HEADER_BYTES = 14;

    /**
     * What was sent, from one reading: {@code bytes} and {@code packets} as the kernel counts them, and the data in
     * them. The first two only ever grow; the data can dip by a few bytes when a packet carries fewer headers
     * than any TCP one (an ARP request), so a restarted counter is told by {@code bytes}.
     */
    public record Sent(long bytes, long packets, long dataBytes) {}

    private final Path devFile;
    private final Path interfaces;

    @Autowired // the other constructor is for tests
    public NetworkTraffic() {
        this(Path.of("/proc/self/net/dev"), Path.of("/sys/class/net"));
    }

    /**
     * @param devFile    the {@code /proc/net/dev} to read
     * @param interfaces the {@code /sys/class/net} that tells each interface's type
     */
    public NetworkTraffic(Path devFile, Path interfaces) {
        this.devFile = devFile;
        this.interfaces = interfaces;
    }

    /**
     * What was sent on every interface but loopback since the container started, or empty if unknown. The data is
     * the bytes less each packet's least possible headers: what Render bills, or a little more.
     */
    public Optional<Sent> sent() {
        long bytes = 0;
        long packets = 0;
        long data = 0;
        for (long[] row : rows()) {
            bytes += row[1];
            packets += row[2];
            data += row[3];
        }
        // A container always sends something (the database, Kafka) before anyone asks: zeros mean no real counter.
        return bytes > 0 ? Optional.of(new Sent(bytes, packets, data)) : Optional.empty();
    }

    /** Bytes sent, headers included, or empty if unknown. */
    public OptionalLong sentBytes() {
        return sent().map(s -> OptionalLong.of(s.bytes())).orElse(OptionalLong.empty());
    }

    /** Bytes received on every interface but loopback since the container started, or empty if unknown. */
    public OptionalLong receivedBytes() {
        if (sent().isEmpty()) {
            return OptionalLong.empty();
        }
        long received = 0;
        for (long[] row : rows()) {
            received += row[0];
        }
        return OptionalLong.of(received);
    }

    @Override
    public void bindTo(MeterRegistry registry) {
        if (sentBytes().isEmpty()) {
            return; // not Linux: no counters rather than zeros that look real
        }
        FunctionCounter.builder("earlybird.network.sent.bytes", this, t -> t.sentBytes().orElse(0))
                .baseUnit("bytes")
                .description("Bytes this container sent, all interfaces but loopback, headers included")
                .register(registry);
        FunctionCounter.builder("earlybird.network.sent.packets", this, t -> t.sent().map(Sent::packets).orElse(0L))
                .baseUnit("packets")
                .description("Packets this container sent, all interfaces but loopback")
                .register(registry);
        FunctionCounter.builder("earlybird.network.sent.data.bytes", this,
                        t -> t.sent().map(Sent::dataBytes).orElse(0L))
                .baseUnit("bytes")
                .description("Bytes sent less each packet's least headers: what Render bills, or a little more")
                .register(registry);
        FunctionCounter.builder("earlybird.network.received.bytes", this, t -> t.receivedBytes().orElse(0))
                .baseUnit("bytes")
                .description("Bytes this container received, all interfaces but loopback")
                .register(registry);
    }

    /**
     * One row per interface but loopback: received bytes, sent bytes, sent packets, and the data in them. Empty when
     * the file can't be read or isn't in the format we know. After the two header lines, each line of
     * {@code /proc/net/dev} is {@code "  eth0: rxBytes rxPackets ... (8 receive fields) txBytes txPackets ..."}.
     */
    private List<long[]> rows() {
        try {
            List<long[]> rows = new ArrayList<>();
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
                if (fields.length < 10) {
                    return List.of();
                }
                long sent = Long.parseLong(fields[8]);
                long packets = Long.parseLong(fields[9]);
                rows.add(new long[] {Long.parseLong(fields[0]), sent, packets,
                        Math.max(0, sent - packets * headerBytes(name))});
            }
            return rows;
        } catch (IOException | RuntimeException e) {
            return List.of(); // not Linux, or a format we don't know: no figure rather than a wrong one
        }
    }

    /** The least headers a packet sent on this interface carries: Ethernet only where it's an Ethernet interface. */
    private long headerBytes(String name) {
        try {
            boolean ethernet = Files.readString(interfaces.resolve(name).resolve("type")).strip().equals("1");
            return IP_TCP_HEADER_BYTES + (ethernet ? ETHERNET_HEADER_BYTES : 0);
        } catch (IOException | RuntimeException e) {
            return IP_TCP_HEADER_BYTES; // unknown: the smaller figure, so nothing is taken off that was sent
        }
    }
}
