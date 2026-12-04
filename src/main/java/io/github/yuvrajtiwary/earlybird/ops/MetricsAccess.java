package io.github.yuvrajtiwary.earlybird.ops;

import io.github.yuvrajtiwary.earlybird.common.RequestPaths;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.binder.MeterBinder;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.Locale;
import java.util.function.Supplier;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * {@code /actuator/prometheus} is for the operator only (spec: {@code METRICS_TOKEN}). It answers 404 while no token
 * is configured and 401 without {@code Authorization: Bearer <token>}; the token is compared in constant time.
 * Issue #54: it is how we see memory, garbage collection and uptime on a 512 MB instance we can't otherwise watch.
 */
class MetricsAccess extends OncePerRequestFilter {

    static final String PATH = "/actuator/prometheus";

    private final Supplier<String> configuredToken;

    /**
     * The token is read on each request, not here: servlet filters are built while the web server starts, before
     * the rest of the application, and reading settings that early binds them before tests (and anything else
     * registered later) have added their values.
     */
    MetricsAccess(Supplier<String> token) {
        this.configuredToken = token;
    }

    /**
     * Judged on the decoded, normalised path that routing uses (issue #184): the raw URI of
     * {@code /actuator/%70rometheus} doesn't start with {@link #PATH}, yet it reaches the endpoint. Case is ignored,
     * so the guard covers more than routing does, never less.
     */
    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        return !RequestPaths.of(request).toLowerCase(Locale.ROOT).startsWith(PATH);
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String configured = configuredToken.get();
        if (configured == null || configured.isBlank()) {
            response.sendError(HttpServletResponse.SC_NOT_FOUND);
            return;
        }
        String header = request.getHeader("Authorization");
        byte[] given = header != null && header.startsWith("Bearer ")
                ? header.substring("Bearer ".length()).strip().getBytes(StandardCharsets.UTF_8)
                : new byte[0];
        if (!MessageDigest.isEqual(configured.getBytes(StandardCharsets.UTF_8), given)) {
            response.setHeader("WWW-Authenticate", "Bearer");
            response.sendError(HttpServletResponse.SC_UNAUTHORIZED);
            return;
        }
        chain.doFilter(request, response);
    }

    /**
     * {@code process.memory.rss}: the process's resident memory, read from {@code /proc/self/status} on Linux. It is
     * what a container's memory limit counts, unlike the JVM's own heap and non-heap figures. NaN elsewhere.
     */
    static MeterBinder residentMemory() {
        return registry -> Gauge.builder("process.memory.rss", MetricsAccess::residentBytes)
                .baseUnit("bytes")
                .description("Resident set size of this process")
                .register(registry);
    }

    static double residentBytes() {
        return residentBytes(Path.of("/proc/self/status"));
    }

    static double residentBytes(Path status) {
        try {
            for (String line : Files.readAllLines(status)) {
                if (line.startsWith("VmRSS:")) {
                    String[] parts = line.substring("VmRSS:".length()).trim().split("\\s+");
                    return Double.parseDouble(parts[0]) * 1024; // reported in kB
                }
            }
        } catch (IOException | RuntimeException e) {
            // not Linux, or unreadable: no figure rather than a wrong one
        }
        return Double.NaN;
    }
}
