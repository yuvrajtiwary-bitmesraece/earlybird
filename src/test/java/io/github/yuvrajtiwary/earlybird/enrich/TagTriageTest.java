package io.github.yuvrajtiwary.earlybird.enrich;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.yuvrajtiwary.earlybird.common.Ids;
import io.github.yuvrajtiwary.earlybird.persistence.Posting;
import io.github.yuvrajtiwary.earlybird.persistence.Source;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/** Issue #116: which postings get a Gemini call. The examples are real titles and locations from production. */
class TagTriageTest {

    private static Posting posting(String title, String location) {
        return new Posting(Ids.newId(), 1, Source.GREENHOUSE, "1", "https://x", title, "Acme", location, List.of(),
                null, Instant.EPOCH, Instant.EPOCH, 0, null, "h", "text", false, null, false);
    }

    @ParameterizedTest(name = "{0} | {1} -> {2}")
    @CsvSource(delimiter = '|', nullValues = "null", value = {
        // Could reach a user: in India or remote, tech, not senior.
        "Software Engineer                       | Bengaluru, India                  | true",
        "Software Development Engineer I         | Hyderabad, IN · Hybrid            | true",
        "Member of Technical Staff               | Remote                            | true",
        "Graduate Trainee                        | null                              | true",
        "Associate Applications Support Specialist | Hyderabad, India                | true",
        "GSOC Analyst                            | Chennai, India · On-site          | true",
        "Data Analyst Intern                     | Remote - APAC                     | true",
        "Senior Software Engineer Intern         | Pune                              | true",
        // Issue #174: product, analyst and engineering-manager roles are worth a call too, if not senior.
        "Associate Product Manager               | Bengaluru, India                  | true",
        "Business Analyst                        | Gurugram, Haryana, India          | true",
        // Issue #186: a level glued to the code used to hide it from the tech screen.
        "SDE1                                    | Bengaluru, India                  | true",
        "SDET1                                   | Remote                            | true",
        "Director, Product Management            | Bengaluru, India                  | false",
        // Abroad with no remote word: no user's place fits.
        "Software Engineer, Backend              | South San Francisco, CA           | false",
        "Backend Engineer                        | Indianapolis, IN                  | false",
        // Senior or staff+: the keyword tags are enough for the experienced users these reach (issue #188).
        "Senior Software Engineer                | Bengaluru, India                  | false",
        "Lead Engineer - R01570887               | Bangalore, Karnataka, India       | false",
        "Principal Applied Scientist             | Hyderabad, India                  | false",
        "Senior Member of Technical Staff        | Remote                            | false",
        "Engineering Manager                     | Remote                            | false",
        // Not tech: no user's role fits.
        "Account Executive                       | Mumbai, India                     | false",
        "Logistics Technician                    | Chennai, India                    | false",
        "Customer Success Associate              | Remote                            | false",
    })
    void asksOnlyAboutPostingsThatCouldReachAUser(String title, String location, boolean worth) {
        assertThat(TagTriage.worthAsking(posting(title, location))).isEqualTo(worth);
    }

    @Test
    void theScreenAgreesWithTheKeywordTagsASkippedPostingGets() {
        FallbackTagger fallback = new FallbackTagger(SkillVocabulary.fromClasspath());
        // Skipped as senior, so the keyword tags say senior and the posting reaches only users with the years.
        assertThat(fallback.tag(posting("Lead Engineer", "Pune"), Instant.EPOCH).seniority().name())
                .isIn("SENIOR", "STAFF_PLUS");
        // Asked, because the keyword tagger would call it staff+ though it's a title at every level.
        assertThat(TagTriage.seniorOnly("Member of Technical Staff")).isFalse();
    }

    @Test
    void aPostingIsFreshForAnHourAfterItIsFirstSeen() {
        Instant now = Instant.parse("2026-12-02T06:00:00Z");
        Posting seenAt = posting("Software Engineer", "Pune");
        assertThat(TagTriage.isFresh(firstSeen(seenAt, now.minus(Duration.ofMinutes(59))), now)).isTrue();
        assertThat(TagTriage.isFresh(firstSeen(seenAt, now.minus(Duration.ofMinutes(61))), now)).isFalse();
    }

    private static Posting firstSeen(Posting p, Instant at) {
        return new Posting(p.id(), p.boardId(), p.source(), p.externalId(), p.url(), p.title(), p.company(),
                p.locationRaw(), p.departments(), p.sourcePublishedAt(), at, at, 0, null, "h", "text", false, null,
                false);
    }
}
