package io.github.yuvrajtiwary.earlybird.common;

import io.micrometer.core.instrument.FunctionCounter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.binder.MeterBinder;
import java.util.concurrent.atomic.AtomicLong;
import org.apache.catalina.AccessLog;
import org.apache.catalina.connector.Request;
import org.apache.catalina.connector.Response;
import org.apache.catalina.valves.ValveBase;
import org.apache.tomcat.util.buf.MessageBytes;
import org.apache.tomcat.util.http.MimeHeaders;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.tomcat.servlet.TomcatServletWebServerFactory;
import org.springframework.boot.web.server.WebServerFactoryCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.stereotype.Component;

/**
 * The data this app sent answering Render's own health checks (issue #245). Render checks
 * {@code /actuator/health/liveness} every few seconds, about 840 times an hour, from inside its network. The answers
 * leave the container, so {@link NetworkTraffic} counts them, but they never reach the public internet, which is all
 * Render bills: its graph splits the month's traffic into requests the app made and answers to the internet, and the
 * checks are in neither (answers to the internet were 0.04 MB that hour; the checks' alone would be ~0.35 MB).
 *
 * <p>Counted by a Tomcat access log after each answer: its status line, headers and body as written to the socket,
 * the data {@link NetworkTraffic#sent} counts (it takes the packets' own headers off). A request that came
 * through Render's edge carries {@code CF-Connecting-IP}: that's a visitor's (or a monitor's), billed like any page,
 * and isn't counted here.
 *
 * <p>Exported as {@code earlybird.network.probe.bytes}.
 */
@Component
public class ProbeTraffic implements MeterBinder {

    static final String PROBE_PATH = "/actuator/health";
    private static final String EDGE_HEADER = "CF-Connecting-IP";

    private final AtomicLong bytes = new AtomicLong();

    /** Data sent answering Render's health checks since this process started. */
    public long bytes() {
        return bytes.get();
    }

    void answered(long answerBytes) {
        if (answerBytes > 0) {
            bytes.addAndGet(answerBytes);
        }
    }

    /** A request for the health endpoints that didn't come through Render's edge. */
    static boolean isProbe(String uri, String edgeAddress) {
        return uri != null && (uri.equals(PROBE_PATH) || uri.startsWith(PROBE_PATH + "/"))
                && (edgeAddress == null || edgeAddress.isBlank());
    }

    /** The status line and headers as Tomcat writes them: {@code "HTTP/1.1 200 \r\n"}, the headers, a blank line. */
    static long headerBytes(int status, MimeHeaders headers) {
        long total = "HTTP/1.1 ".length() + String.valueOf(status).length() + " \r\n".length();
        for (int i = 0; i < headers.size(); i++) {
            total += length(headers.getName(i)) + ": ".length() + length(headers.getValue(i)) + "\r\n".length();
        }
        return total + "\r\n".length();
    }

    private static long length(MessageBytes value) {
        return value == null ? 0 : value.toString().length();
    }

    @Override
    public void bindTo(MeterRegistry registry) {
        FunctionCounter.builder("earlybird.network.probe.bytes", this, ProbeTraffic::bytes)
                .baseUnit("bytes")
                .description("Data sent answering Render's own health checks (not billed)")
                .register(registry);
    }

    /** Puts the counting valve into Tomcat, whatever the process's roles: every process answers health checks. */
    @Configuration(proxyBeanMethods = false)
    static class Config {

        @Bean
        WebServerFactoryCustomizer<TomcatServletWebServerFactory> probeTrafficValve(
                ObjectProvider<ProbeTraffic> probes) {
            return factory -> factory.addContextValves(new Valve(probes::getObject));
        }
    }

    /**
     * An access log, so Tomcat calls {@link #log} once the answer is written, with its body's bytes as sent (after
     * compression and chunking). It changes nothing about the response.
     */
    static final class Valve extends ValveBase implements AccessLog {

        private final java.util.function.Supplier<ProbeTraffic> probes;

        Valve(java.util.function.Supplier<ProbeTraffic> probes) {
            super(true);
            this.probes = probes;
        }

        @Override
        public void invoke(Request request, Response response) throws java.io.IOException,
                jakarta.servlet.ServletException {
            getNext().invoke(request, response);
        }

        @Override
        public void log(Request request, Response response, long time) {
            if (!isProbe(request.getRequestURI(), request.getHeader(EDGE_HEADER))) {
                return;
            }
            var answer = response.getCoyoteResponse();
            probes.get().answered(headerBytes(answer.getStatus(), answer.getMimeHeaders())
                    + response.getBytesWritten(false));
        }

        @Override
        public void setRequestAttributesEnabled(boolean enabled) {
            // Not needed: only the request's path and one header are read.
        }

        @Override
        public boolean getRequestAttributesEnabled() {
            return false;
        }
    }
}
