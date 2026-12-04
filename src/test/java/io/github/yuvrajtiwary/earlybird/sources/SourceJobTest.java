package io.github.yuvrajtiwary.earlybird.sources;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;

class SourceJobTest {

    @Test
    void formatsLocations() {
        assertThat(SourceJob.formatLocation(List.of("Bengaluru", "Pune"), "IN", "hybrid"))
                .isEqualTo("Bengaluru / Pune, IN · Hybrid");
        assertThat(SourceJob.formatLocation(List.of("Remote (EMEA)"), null, "Remote")).isEqualTo("Remote (EMEA)");
        assertThat(SourceJob.formatLocation(List.of("India"), "IN", "remote")).isEqualTo("India, IN · Remote");
        assertThat(SourceJob.formatLocation(List.of(), null, "OnSite")).isEqualTo("On-site");
        assertThat(SourceJob.formatLocation(Arrays.asList(null, " "), null, "unspecified")).isNull();
    }

    @Test
    void normalizesFields() {
        var job = new SourceJob("1", "  Senior   Engineer ", "https://x", "  ", Arrays.asList("Eng", null, " ", "Eng"),
                null, "word ".repeat(1000));

        assertThat(job.title()).isEqualTo("Senior Engineer");
        assertThat(job.locationRaw()).isNull();
        assertThat(job.departments()).containsExactly("Eng");
        assertThat(job.description().length()).isLessThanOrEqualTo(SourceJob.MAX_DESCRIPTION);
    }

    /** Issue #190: Postgres text can't hold U+0000, and one failed the whole board's check on every tick. */
    @Test
    void dropsNulCharactersThePostgresTextTypeRefuses() {
        var job = new SourceJob("JR\u00001", "Software\u0000 Engineer", "https://x/\u0000a", "Pune\u0000",
                List.of("Eng\u0000", "\u0000"), null, "Build\u0000 things");

        assertThat(List.of(job.externalId(), job.title(), job.url(), job.locationRaw(), job.description()))
                .containsExactly("JR1", "Software Engineer", "https://x/a", "Pune", "Build things");
        assertThat(job.departments()).containsExactly("Eng");
        assertThat(new SourceJob("1", "T", "u", "\u0000 ", List.of(), null, null).locationRaw()).isNull();
    }
}
