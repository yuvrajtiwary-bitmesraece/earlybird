package io.github.yuvrajtiwary.earlybird.ops;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

/** Issue #54: the Prometheus endpoint is the operator's, behind METRICS_TOKEN, and shows resident memory. */
class MetricsAccessTest {

    private static MockHttpServletResponse call(MetricsAccess filter, String path, String authorization)
            throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", path);
        if (authorization != null) {
            request.addHeader("Authorization", authorization);
        }
        MockHttpServletResponse response = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();
        filter.doFilter(request, response, chain);
        if (chain.getRequest() != null) {
            response.setStatus(299); // reached the endpoint
        }
        return response;
    }

    @Test
    void onlyTheRightBearerTokenGetsThrough() throws Exception {
        MetricsAccess filter = new MetricsAccess(() -> "s3cret");

        assertThat(call(filter, MetricsAccess.PATH, null).getStatus()).isEqualTo(401);
        assertThat(call(filter, MetricsAccess.PATH, "Bearer wrong").getStatus()).isEqualTo(401);
        assertThat(call(filter, MetricsAccess.PATH, "s3cret").getStatus()).isEqualTo(401); // not a bearer header
        assertThat(call(filter, MetricsAccess.PATH, "Bearer s3cret").getStatus()).isEqualTo(299);
        assertThat(call(filter, "/actuator/health/liveness", null).getStatus()).isEqualTo(299); // other paths untouched
    }

    /** Issue #184: Spring routes these to the endpoint too, so the filter must see them as the endpoint. */
    @Test
    void encodedOrDecoratedPathsToTheEndpointNeedTheTokenToo() throws Exception {
        MetricsAccess filter = new MetricsAccess(() -> "s3cret");

        for (String path : new String[] {"/actuator/%70rometheus", "/actuator;x/prometheus", "/actuator//prometheus",
                "/actuator/./prometheus", "/actuator/health/../prometheus", "/ACTUATOR/prometheus"}) {
            assertThat(call(filter, path, null).getStatus()).as(path).isEqualTo(401);
            assertThat(call(filter, path, "Bearer s3cret").getStatus()).as(path).isEqualTo(299);
        }
    }

    @Test
    void withoutATokenTheEndpointDoesNotExist() throws Exception {
        assertThat(call(new MetricsAccess(() -> ""), MetricsAccess.PATH, "Bearer ").getStatus()).isEqualTo(404);
        assertThat(call(new MetricsAccess(() -> null), MetricsAccess.PATH, null).getStatus()).isEqualTo(404);
    }

    @Test
    void residentMemoryIsReadFromProcStatus(@TempDir Path dir) throws Exception {
        Path status = dir.resolve("status");
        Files.writeString(status, "Name:\tjava\nVmPeak:\t 900000 kB\nVmRSS:\t  123456 kB\nThreads:\t42\n");

        assertThat(MetricsAccess.residentBytes(status)).isEqualTo(123456 * 1024.0);
        assertThat(MetricsAccess.residentBytes(dir.resolve("missing"))).isNaN();
    }
}
