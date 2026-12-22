package io.github.yuvrajtiwary.earlybird.common;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import org.apache.catalina.Context;
import org.apache.catalina.startup.Tomcat;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Issue #245: the answers to Render's health checks, counted as the bytes Tomcat writes to the socket, so the
 * bandwidth governor can leave them out of what Render bills. Checked against a real Tomcat and a raw socket.
 */
class ProbeTrafficTest {

    @TempDir
    Path base;

    private Tomcat tomcat;
    private ProbeTraffic probes;
    private int port;

    @BeforeEach
    void startTomcat() throws Exception {
        probes = new ProbeTraffic();
        tomcat = new Tomcat();
        tomcat.setBaseDir(Files.createDirectories(base.resolve("tomcat")).toString());
        tomcat.setPort(0);
        Context context = tomcat.addContext("", base.toString());
        Tomcat.addServlet(context, "health", new HttpServlet() {
            @Override
            protected void doGet(HttpServletRequest request, HttpServletResponse response) throws IOException {
                response.setContentType("application/vnd.spring-boot.actuator.v3+json");
                response.setHeader("Content-Security-Policy", "default-src 'self'");
                response.getWriter().write("{\"status\":\"UP\"}");
            }
        });
        context.addServletMappingDecoded("/*", "health");
        context.getPipeline().addValve(new ProbeTraffic.Valve(() -> probes));
        tomcat.start();
        port = tomcat.getConnector().getLocalPort();
    }

    @AfterEach
    void stopTomcat() throws Exception {
        tomcat.stop();
        tomcat.destroy();
    }

    @Test
    void aHealthCheckCountsTheBytesWrittenToTheSocket() throws Exception {
        long received = exchange("GET /actuator/health/liveness HTTP/1.1\r\nHost: x\r\nConnection: close\r\n\r\n");

        await().atMost(Duration.ofSeconds(5)).until(() -> probes.bytes() > 0);
        assertThat(probes.bytes()).isEqualTo(received);
    }

    @Test
    void checksOnOneKeptAliveConnectionAreEachCounted() throws Exception {
        String check = "GET /actuator/health/liveness HTTP/1.1\r\nHost: x\r\n\r\n";
        long received = exchange(check + check.replace("\r\n\r\n", "\r\nConnection: close\r\n\r\n"));

        await().atMost(Duration.ofSeconds(5)).until(() -> probes.bytes() >= received);
        Thread.sleep(200); // the second check is logged after the first
        assertThat(probes.bytes()).isEqualTo(received);
    }

    @Test
    void requestsThroughRendersEdgeAndOtherPagesAreNotChecks() throws Exception {
        exchange("GET /actuator/health/liveness HTTP/1.1\r\nHost: x\r\nCF-Connecting-IP: 203.0.113.9\r\n"
                + "Connection: close\r\n\r\n");
        exchange("GET /live HTTP/1.1\r\nHost: x\r\nConnection: close\r\n\r\n");
        exchange("GET /actuator/healthy HTTP/1.1\r\nHost: x\r\nConnection: close\r\n\r\n");
        long received = exchange("GET /actuator/health HTTP/1.1\r\nHost: x\r\nConnection: close\r\n\r\n");

        await().atMost(Duration.ofSeconds(5)).until(() -> probes.bytes() > 0);
        Thread.sleep(200); // a wrongly counted earlier request would have been logged by now too
        assertThat(probes.bytes()).isEqualTo(received);
    }

    @Test
    void exportedAsACounter() {
        var registry = new SimpleMeterRegistry();
        probes.bindTo(registry);
        probes.answered(100);

        assertThat(registry.get("earlybird.network.probe.bytes").functionCounter().count())
                .isEqualTo(100);
    }

    /** Sends the request bytes and returns how many bytes came back before the server closed the connection. */
    private long exchange(String request) throws IOException {
        try (Socket socket = new Socket("localhost", port)) {
            socket.setSoTimeout(5000);
            socket.getOutputStream().write(request.getBytes(StandardCharsets.US_ASCII));
            socket.getOutputStream().flush();
            InputStream in = socket.getInputStream();
            ByteArrayOutputStream answer = new ByteArrayOutputStream();
            in.transferTo(answer);
            return answer.size();
        }
    }
}
