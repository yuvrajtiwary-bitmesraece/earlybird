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
}
