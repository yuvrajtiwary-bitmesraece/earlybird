package io.github.yuvrajtiwary.earlybird;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.yuvrajtiwary.earlybird.support.IntegrationTest;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Value;

@IntegrationTest
class HealthIT {

    @Value("${local.server.port}")
    int port;

    private HttpResponse<String> get(String path) throws Exception {
        try (HttpClient http = HttpClient.newHttpClient()) {
            return http.send(HttpRequest.newBuilder(URI.create("http://localhost:" + port + path)).build(),
                    HttpResponse.BodyHandlers.ofString());
        }
    }

    @Test
    void readinessIsUpWhenTheDatabaseIsReachable() throws Exception {
        HttpResponse<String> response = get("/actuator/health/readiness");
        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.body()).contains("\"status\":\"UP\"");
    }

    @Test
    void livenessIsUp() throws Exception {
        HttpResponse<String> response = get("/actuator/health/liveness");
        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.body()).contains("\"status\":\"UP\"");
    }

    /** Issue #22: the deploy workflow waits until production's /actuator/info reports the commit it deployed. */
    @Test
    void infoShowsTheVersionAndCommit() throws Exception {
        HttpResponse<String> response = get("/actuator/info");

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.body())
                .contains("\"app\":{\"commit\":\"unknown\"}") // no GIT_COMMIT outside the image
                .containsPattern("\"build\":\\{[^}]*\"version\":\"\\d+\\.\\d+\\.\\d+");
    }

    @Test
    void healthDetailsAreNotPublic() throws Exception {
        assertThat(get("/actuator/health").body()).doesNotContain("postgres", "PostgreSQL", "components");
    }

    /** Issue #54: memory and uptime for the operator only, behind METRICS_TOKEN as the spec says. */
    @Test
    void prometheusNeedsTheMetricsToken() throws Exception {
        assertThat(get("/actuator/prometheus").statusCode()).isEqualTo(401);
        try (HttpClient http = HttpClient.newHttpClient()) {
            HttpResponse<String> wrong = http.send(HttpRequest.newBuilder(
                            URI.create("http://localhost:" + port + "/actuator/prometheus"))
                    .header("Authorization", "Bearer not-the-token").build(), HttpResponse.BodyHandlers.ofString());
            assertThat(wrong.statusCode()).isEqualTo(401);
            HttpResponse<String> right = http.send(HttpRequest.newBuilder(
                            URI.create("http://localhost:" + port + "/actuator/prometheus"))
                    .header("Authorization", "Bearer test-metrics-token").build(), HttpResponse.BodyHandlers.ofString());
            assertThat(right.statusCode()).isEqualTo(200);
            assertThat(right.body()).contains("jvm_memory_used_bytes", "process_uptime_seconds", "process_memory_rss_bytes");
        }
    }

    /** Issue #184: routing decodes the path and drops {@code ;} parameters, so these reach the endpoint too. */
    @Test
    void anEncodedOrDecoratedPathDoesNotSkipTheToken() throws Exception {
        for (String path : new String[] {"/actuator/%70rometheus", "/actuator;x/prometheus"}) {
            HttpResponse<String> response = get(path);
            assertThat(response.statusCode()).as(path).isEqualTo(401);
            assertThat(response.body()).as(path).doesNotContain("jvm_memory_used_bytes");
        }
    }
}
