package io.github.yuvrajtiwary.earlybird.common;

import io.micrometer.core.instrument.FunctionCounter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.binder.MeterBinder;
import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.time.Duration;
import java.util.EnumMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.LongAdder;
import jdk.jfr.FlightRecorder;
import jdk.jfr.consumer.RecordedEvent;
import jdk.jfr.consumer.RecordingStream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.SmartLifecycle;
import org.springframework.stereotype.Component;

/**
 * The bytes this app writes to its sockets, by who they go to (issue #247). The governor's count ({@link
 * NetworkTraffic}) is the container's packets less their headers: it can't tell the database from Kafka, and an
 * hour it counted 1.88 MB Render billed 1.45 MB for, while the parts the app knows about added up to ~0.8 MB.
 *
 * <p>The JVM's flight recorder reports every write to a socket ({@code jdk.SocketWrite}): the bytes handed to the
 * socket, which for TLS connections are the encrypted records, so exactly the data of the TCP packets. Only that
 * event is recorded, without stack traces; there are a few thousand an hour. A connection the app opened carries the
 * host name it was opened to; one it accepted (Render's proxy and health checks asking for a page) has only the
 * private address it came from: those are {@link Peer#ANSWERS}. Aiven names only the bootstrap address; it hands out
 * its brokers as IP addresses, so a nameless address on the bootstrap's port is {@link Peer#KAFKA}.
 *
 * <p>Exported as {@code earlybird.network.socket.sent.bytes} and {@code earlybird.network.socket.writes}, tagged with
 * the peer. Without a flight recorder (or with {@code earlybird.network.socket-traffic=false}) nothing is counted.
 */
@Component
@ConditionalOnProperty(name = "earlybird.network.socket-traffic", havingValue = "true", matchIfMissing = true)
public class SocketTraffic implements MeterBinder, SmartLifecycle {

    private static final Logger log = LoggerFactory.getLogger(SocketTraffic.class);

    static final String EVENT = "jdk.SocketWrite";

    /** Who a socket's bytes went to. */
    public enum Peer {
        /** Answers to requests the app accepted: pages, QStash's calls, Render's health checks. */
        ANSWERS,
        DATABASE,
        KAFKA,
        REDIS,
        WORKDAY,
        GREENHOUSE,
        LEVER,
        ASHBY,
        KEKA,
        ORACLE,
        EIGHTFOLD,
        ZOHO,
        GEMINI,
        TELEGRAM,
        /** Any other host: a careers site of its own, a discovery lookup, an address without a name. */
        OTHER;

        String tag() {
            return name().toLowerCase(Locale.ROOT);
        }
    }

    /** Domains and their peers: a host is the domain itself or ends with "." and the domain. */
    private static final List<Map.Entry<String, Peer>> DOMAINS = List.of(
            Map.entry("supabase.com", Peer.DATABASE),
            Map.entry("supabase.co", Peer.DATABASE),
            Map.entry("aivencloud.com", Peer.KAFKA),
            Map.entry("upstash.io", Peer.REDIS),
            Map.entry("myworkdayjobs.com", Peer.WORKDAY),
            Map.entry("myworkdaysite.com", Peer.WORKDAY),
            Map.entry("greenhouse.io", Peer.GREENHOUSE),
            Map.entry("lever.co", Peer.LEVER),
            Map.entry("ashbyhq.com", Peer.ASHBY),
            Map.entry("keka.com", Peer.KEKA),
            Map.entry("oraclecloud.com", Peer.ORACLE),
            Map.entry("eightfold.ai", Peer.EIGHTFOLD),
            Map.entry("zohorecruit.com", Peer.ZOHO),
            Map.entry("zohorecruit.in", Peer.ZOHO),
            Map.entry("zohorecruit.eu", Peer.ZOHO),
            Map.entry("googleapis.com", Peer.GEMINI),
            Map.entry("telegram.org", Peer.TELEGRAM));

    private final Map<Peer, LongAdder> bytes = new EnumMap<>(Peer.class);
    private final Map<Peer, LongAdder> writes = new EnumMap<>(Peer.class);
    private final Set<Integer> kafkaPorts;
    private volatile RecordingStream stream;

    /** @param kafkaBootstrap Kafka's bootstrap servers ({@code host:port,...}); empty without Kafka */
    public SocketTraffic(@Value("${earlybird.kafka.bootstrap-servers:}") String kafkaBootstrap) {
        this.kafkaPorts = ports(kafkaBootstrap);
        for (Peer peer : Peer.values()) {
            bytes.put(peer, new LongAdder());
            writes.put(peer, new LongAdder());
        }
    }

    /** The ports of a {@code host:port,...} list; entries without a port are left out. */
    static Set<Integer> ports(String servers) {
        if (servers == null || servers.isBlank()) {
            return Set.of();
        }
        java.util.HashSet<Integer> ports = new java.util.HashSet<>();
        for (String server : servers.split(",")) {
            int colon = server.lastIndexOf(':');
            if (colon > 0) {
                try {
                    int port = Integer.parseInt(server.substring(colon + 1).strip());
                    if (port > 0 && port <= 65535) {
                        ports.add(port);
                    }
                } catch (NumberFormatException e) {
                    // not a port: left out
                }
            }
        }
        return Set.copyOf(ports);
    }

    /** Bytes written to this peer's sockets since the counting started. */
    public long bytes(Peer peer) {
        return bytes.get(peer).sum();
    }

    /**
     * The peer a socket write went to, from the event's host and address. The host is the name the connection was
     * opened to; a connection the app accepted has none, and the event gives the address itself (or nothing) instead.
     * A nameless private address is a connection the app accepted.
     */
    Peer peer(String host, String address, int port) {
        Peer peer = peer(host, address);
        return peer == Peer.OTHER && kafkaPorts.contains(port) && isNameless(host, address) ? Peer.KAFKA : peer;
    }

    private static boolean isNameless(String host, String address) {
        return host == null || host.isBlank() || host.equals(address) || isLiteral(host);
    }

    static Peer peer(String host, String address) {
        if (isNameless(host, address)) {
            return isPrivate(address == null || address.isBlank() ? host : address) ? Peer.ANSWERS : Peer.OTHER;
        }
        String h = host.strip().toLowerCase(Locale.ROOT);
        if (h.endsWith(".")) {
            h = h.substring(0, h.length() - 1);
        }
        for (Map.Entry<String, Peer> domain : DOMAINS) {
            if (h.equals(domain.getKey()) || h.endsWith("." + domain.getKey())) {
                return domain.getValue();
            }
        }
        return Peer.OTHER;
    }

    private static boolean isLiteral(String host) {
        try {
            InetAddress.ofLiteral(host.strip());
            return true;
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    /** Loopback, link-local, RFC 1918, shared (100.64.0.0/10) and unique-local IPv6 addresses. */
    static boolean isPrivate(String address) {
        if (address == null || address.isBlank()) {
            return false;
        }
        InetAddress a;
        try {
            a = InetAddress.ofLiteral(address.strip());
        } catch (IllegalArgumentException e) {
            return false;
        }
        if (a.isLoopbackAddress() || a.isLinkLocalAddress() || a.isSiteLocalAddress()) {
            return true;
        }
        byte[] b = a.getAddress();
        if (a instanceof Inet4Address) {
            return (b[0] & 0xff) == 100 && (b[1] & 0xc0) == 64;
        }
        return a instanceof Inet6Address && (b[0] & 0xfe) == 0xfc;
    }

    void count(String host, String address, int port, long written) {
        if (written <= 0) {
            return;
        }
        Peer peer = peer(host, address, port);
        bytes.get(peer).add(written);
        writes.get(peer).increment();
    }

    private void record(RecordedEvent event) {
        try {
            int port = event.getInt("port");
            if (port <= 0) {
                return; // a Unix domain socket, which never leaves the container
            }
            count(event.getString("host"), event.getString("address"), port, event.getLong("bytesWritten"));
        } catch (RuntimeException e) {
            log.debug("Couldn't count a socket write: {}", e.toString());
        }
    }

    @Override
    public void bindTo(MeterRegistry registry) {
        for (Peer peer : Peer.values()) {
            FunctionCounter.builder("earlybird.network.socket.sent.bytes", bytes.get(peer), LongAdder::sum)
                    .description("Bytes this process wrote to sockets (TLS records included), by peer")
                    .baseUnit("bytes")
                    .tag("peer", peer.tag())
                    .register(registry);
            FunctionCounter.builder("earlybird.network.socket.writes", writes.get(peer), LongAdder::sum)
                    .description("Writes this process made to sockets, by peer")
                    .tag("peer", peer.tag())
                    .register(registry);
        }
    }

    @Override
    public synchronized void start() {
        if (stream != null) {
            return;
        }
        if (!FlightRecorder.isAvailable()) {
            log.info("No flight recorder in this JVM: socket bytes by peer aren't counted");
            return;
        }
        try {
            RecordingStream s = new RecordingStream();
            s.enable(EVENT).withThreshold(Duration.ZERO).withoutStackTrace();
            s.setMaxAge(Duration.ofMinutes(1));
            s.setReuse(true);
            s.setOrdered(false);
            s.onEvent(EVENT, this::record);
            s.startAsync();
            stream = s;
        } catch (RuntimeException e) {
            log.warn("Couldn't start counting socket bytes by peer: {}", e.toString());
        }
    }

    @Override
    public synchronized void stop() {
        RecordingStream s = stream;
        stream = null;
        if (s != null) {
            s.close();
        }
    }

    @Override
    public boolean isRunning() {
        return stream != null;
    }

    /** First to start and last to stop, so the other parts' connections and their closing are counted. */
    @Override
    public int getPhase() {
        return Integer.MIN_VALUE;
    }
}
