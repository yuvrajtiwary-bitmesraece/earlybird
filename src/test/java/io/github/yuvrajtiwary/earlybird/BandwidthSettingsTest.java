package io.github.yuvrajtiwary.earlybird;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Arrays;
import org.junit.jupiter.api.Test;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.env.PropertySource;
import org.springframework.core.io.ClassPathResource;

/** Issue #249: settings that keep the bytes the app sends down, since Render's free plan bills every one. */
class BandwidthSettingsTest {

    private static PropertySource<?> app() throws Exception {
        return new YamlPropertySourceLoader().load("application", new ClassPathResource("application.yml")).getFirst();
    }

    /** A metrics scrape left the container as ~220 KB of plain text that Render's edge sent on as ~13 KB. */
    @Test
    void plainTextIsCompressedButNotTheHealthAnswers() throws Exception {
        var types = Arrays.stream(String.valueOf(app().getProperty("server.compression.mime-types")).split(","))
                .map(String::strip).toList();

        assertThat(String.valueOf(app().getProperty("server.compression.enabled"))).isEqualTo("true");
        assertThat(types).contains("text/html", "application/json", "text/plain", "application/openmetrics-text",
                "text/javascript");
        // the health answers (15 bytes, length unknown up front) would be gzipped into more bytes
        assertThat(types).doesNotContain("application/vnd.spring-boot.actuator.v3+json");
    }

    /**
     * One idle connection meant ~25 new database connections an hour, and statements were prepared only after 5 runs
     * on one connection, so nearly every statement sent its SQL text again.
     */
    @Test
    void databaseConnectionsStayOpenAndStatementsArePreparedOnFirstUse() throws Exception {
        PropertySource<?> app = app();
        assertThat(String.valueOf(app.getProperty("spring.datasource.hikari.minimum-idle")))
                .isEqualTo(String.valueOf(app.getProperty("spring.datasource.hikari.maximum-pool-size")));
        assertThat(Long.parseLong(String.valueOf(app.getProperty("spring.datasource.hikari.max-lifetime"))))
                .isGreaterThanOrEqualTo(3_600_000);
        assertThat(String.valueOf(app.getProperty("spring.datasource.hikari.data-source-properties.prepareThreshold")))
                .isEqualTo("1");
    }
}
