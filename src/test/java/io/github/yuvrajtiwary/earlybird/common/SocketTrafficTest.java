package io.github.yuvrajtiwary.earlybird.common;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import io.github.yuvrajtiwary.earlybird.common.SocketTraffic.Peer;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.channels.SocketChannel;
import java.time.Duration;
import org.junit.jupiter.api.Test;

/** Issue #247: socket bytes by peer, from the flight recorder's socket-write events. */
class SocketTrafficTest {

    @Test
    void hostsAreSortedByTheServiceTheyBelongTo() {
        assertThat(SocketTraffic.peer("aws-0-ap-south-1.pooler.supabase.com", "13.200.1.2")).isEqualTo(Peer.DATABASE);
        assertThat(SocketTraffic.peer("kafka-abc-project.e.aivencloud.com", "34.1.2.3")).isEqualTo(Peer.KAFKA);
        assertThat(SocketTraffic.peer("romantic-werewolf-1.upstash.io", "3.1.2.3")).isEqualTo(Peer.REDIS);
        assertThat(SocketTraffic.peer("adobe.wd5.myworkdayjobs.com", "1.2.3.4")).isEqualTo(Peer.WORKDAY);
        assertThat(SocketTraffic.peer("boards-api.greenhouse.io", "1.2.3.4")).isEqualTo(Peer.GREENHOUSE);
        assertThat(SocketTraffic.peer("api.lever.co", "1.2.3.4")).isEqualTo(Peer.LEVER);
        assertThat(SocketTraffic.peer("api.ashbyhq.com", "1.2.3.4")).isEqualTo(Peer.ASHBY);
        assertThat(SocketTraffic.peer("10decoders.keka.com", "1.2.3.4")).isEqualTo(Peer.KEKA);
        assertThat(SocketTraffic.peer("CX_45001.eeho.fa.us2.oraclecloud.com", "1.2.3.4")).isEqualTo(Peer.ORACLE);
        assertThat(SocketTraffic.peer("vodafone.eightfold.ai", "1.2.3.4")).isEqualTo(Peer.EIGHTFOLD);
        assertThat(SocketTraffic.peer("algoleap.zohorecruit.com", "1.2.3.4")).isEqualTo(Peer.ZOHO);
        assertThat(SocketTraffic.peer("chistats.zohorecruit.in", "1.2.3.4")).isEqualTo(Peer.ZOHO);
        assertThat(SocketTraffic.peer("generativelanguage.googleapis.com", "1.2.3.4")).isEqualTo(Peer.GEMINI);
        assertThat(SocketTraffic.peer("api.telegram.org", "1.2.3.4")).isEqualTo(Peer.TELEGRAM);
        assertThat(SocketTraffic.peer("API.Telegram.org.", "1.2.3.4")).isEqualTo(Peer.TELEGRAM);
        assertThat(SocketTraffic.peer("careers.qualcomm.com", "1.2.3.4")).isEqualTo(Peer.OTHER);
        // a look-alike isn't the service
        assertThat(SocketTraffic.peer("notgreenhouse.io", "1.2.3.4")).isEqualTo(Peer.OTHER);
        assertThat(SocketTraffic.peer("greenhouse.io.example.com", "1.2.3.4")).isEqualTo(Peer.OTHER);
    }

    @Test
    void aNamelessPrivateAddressIsAnAnswerAndAPublicOneIsOther() {
        // an accepted connection: the recorder gives the address as its host
        assertThat(SocketTraffic.peer("10.214.3.7", "10.214.3.7")).isEqualTo(Peer.ANSWERS);
        assertThat(SocketTraffic.peer("10.214.3.7", "")).isEqualTo(Peer.ANSWERS);
        assertThat(SocketTraffic.peer("34.1.2.3", "34.1.2.3")).isEqualTo(Peer.OTHER);
        assertThat(SocketTraffic.peer("", "10.214.3.7")).isEqualTo(Peer.ANSWERS);
        assertThat(SocketTraffic.peer("", "172.20.0.5")).isEqualTo(Peer.ANSWERS);
        assertThat(SocketTraffic.peer("", "192.168.1.9")).isEqualTo(Peer.ANSWERS);
        assertThat(SocketTraffic.peer(null, "100.64.12.1")).isEqualTo(Peer.ANSWERS);
        assertThat(SocketTraffic.peer("", "127.0.0.1")).isEqualTo(Peer.ANSWERS);
        assertThat(SocketTraffic.peer("", "fd12:3456::1")).isEqualTo(Peer.ANSWERS);
        assertThat(SocketTraffic.peer("", "::1")).isEqualTo(Peer.ANSWERS);
        assertThat(SocketTraffic.peer("", "100.128.0.1")).isEqualTo(Peer.OTHER);
        assertThat(SocketTraffic.peer("", "8.8.8.8")).isEqualTo(Peer.OTHER);
        assertThat(SocketTraffic.peer("", "2001:db8::1")).isEqualTo(Peer.OTHER);
        assertThat(SocketTraffic.peer("", "not an address")).isEqualTo(Peer.OTHER);
        assertThat(SocketTraffic.peer("", null)).isEqualTo(Peer.OTHER);
    }

    /** Aiven names only the bootstrap address and hands out its brokers as IP addresses (issue #249). */
    @Test
    void aNamelessAddressOnKafkasPortIsKafka() {
        var traffic = new SocketTraffic("kafka-abc-project.e.aivencloud.com:23456");
        assertThat(traffic.peer("35.200.1.2", "35.200.1.2", 23456)).isEqualTo(Peer.KAFKA);
        assertThat(traffic.peer("", "35.200.1.2", 23456)).isEqualTo(Peer.KAFKA);
        assertThat(traffic.peer("kafka-abc-project.e.aivencloud.com", "35.200.1.1", 23456)).isEqualTo(Peer.KAFKA);
        // a named host on that port is still what its name says, and another port isn't Kafka
        assertThat(traffic.peer("careers.qualcomm.com", "1.2.3.4", 23456)).isEqualTo(Peer.OTHER);
        assertThat(traffic.peer("35.200.1.2", "35.200.1.2", 443)).isEqualTo(Peer.OTHER);
        // an accepted connection from a private address stays an answer
        assertThat(traffic.peer("10.1.2.3", "10.1.2.3", 23456)).isEqualTo(Peer.ANSWERS);
        assertThat(new SocketTraffic("").peer("35.200.1.2", "35.200.1.2", 23456)).isEqualTo(Peer.OTHER);
    }

    @Test
    void bootstrapPortsAreReadFromTheServerList() {
        assertThat(SocketTraffic.ports("a.example.com:23456, b.example.com:23457")).containsExactlyInAnyOrder(23456, 23457);
        assertThat(SocketTraffic.ports("[::1]:9092")).containsExactly(9092);
        assertThat(SocketTraffic.ports("noport, x:0, y:70000, z:abc")).isEmpty();
        assertThat(SocketTraffic.ports("")).isEmpty();
        assertThat(SocketTraffic.ports(null)).isEmpty();
    }

    @Test
    void nothingIsCountedForAnEmptyWrite() {
        var traffic = new SocketTraffic("");
        traffic.count("api.telegram.org", "1.2.3.4", 443, 0);
        traffic.count("api.telegram.org", "1.2.3.4", 443, 120);

        assertThat(traffic.bytes(Peer.TELEGRAM)).isEqualTo(120);
        var registry = new SimpleMeterRegistry();
        traffic.bindTo(registry);
        assertThat(registry.get("earlybird.network.socket.writes").tag("peer", "telegram").functionCounter().count())
                .isEqualTo(1);
        assertThat(registry.get("earlybird.network.socket.sent.bytes").tag("peer", "database").functionCounter()
                .count()).isZero();
    }

    /**
     * A real connection: what the client writes goes to the host it connected to by name (localhost: other), and the
     * server's answer, on a connection it accepted, to {@link Peer#ANSWERS}.
     */
    @Test
    void realSocketWritesAreCountedByPeer() throws Exception {
        var traffic = new SocketTraffic("");
        var registry = new SimpleMeterRegistry();
        traffic.bindTo(registry);
        traffic.start();
        try (var server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            assertThat(traffic.isRunning()).isTrue();
            Thread.sleep(1500); // the recording starts asynchronously
            Thread serverSide = Thread.ofPlatform().start(() -> {
                try (Socket accepted = server.accept(); InputStream in = accepted.getInputStream()) {
                    in.readNBytes(300);
                    accepted.getOutputStream().write(new byte[700]);
                    accepted.getOutputStream().flush();
                } catch (Exception e) {
                    throw new IllegalStateException(e);
                }
            });
            try (var client = SocketChannel.open(new InetSocketAddress(
                    InetAddress.getByAddress("localhost", new byte[] {127, 0, 0, 1}), server.getLocalPort()))) {
                client.write(ByteBuffer.wrap(new byte[300]));
                ByteBuffer answer = ByteBuffer.allocate(700);
                while (answer.hasRemaining() && client.read(answer) >= 0) {
                    // read the whole answer
                }
            }
            serverSide.join(5000);

            await().atMost(Duration.ofSeconds(15)).untilAsserted(() -> {
                assertThat(traffic.bytes(Peer.OTHER)).isGreaterThanOrEqualTo(300);
                assertThat(traffic.bytes(Peer.ANSWERS)).isGreaterThanOrEqualTo(700);
            });
            assertThat(registry.get("earlybird.network.socket.sent.bytes").tag("peer", "answers").functionCounter()
                    .count()).isGreaterThanOrEqualTo(700);
        } finally {
            traffic.stop();
        }
        assertThat(traffic.isRunning()).isFalse();
    }
}
