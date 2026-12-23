package io.github.yuvrajtiwary.earlybird.events;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.yuvrajtiwary.earlybird.common.Ids;
import io.github.yuvrajtiwary.earlybird.persistence.Posting;
import io.github.yuvrajtiwary.earlybird.persistence.Source;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;

class PostingDiscoveredTest {

    private static Posting posting(String description) {
        return new Posting(Ids.newId(), 1, Source.LEVER, "abc", "https://jobs.lever.co/acme/abc", "SDE 1", "Acme",
                "Pune, IN", List.of("Engineering"), null, Instant.parse("2026-11-24T08:30:00Z"),
                Instant.parse("2026-11-24T08:30:00Z"), 0, null, "hash", description, false, null, true);
    }

    @Test
    void carriesThePostingAndItsBoard() {
        Posting p = posting("Java and Kafka");

        PostingDiscovered d = PostingDiscovered.of(p, "acme");

        assertThat(d.postingId()).isEqualTo(p.id());
        assertThat(d.source()).isEqualTo("lever");
        assertThat(d.boardToken()).isEqualTo("acme");
        assertThat(d.title()).isEqualTo("SDE 1");
        assertThat(d.baseline()).isTrue();
    }

    /**
     * Issue #251: the enricher reads the description from the database and uses the event only as a doorbell, so
     * the text isn't sent to Kafka. Even a 3,000-character description in Hindi (~8,600 bytes) leaves a small event.
     */
    @Test
    void theDescriptionStaysInTheDatabase() {
        String hindi = "सॉफ्टवेयर इंजीनियर ".repeat(160);

        PostingDiscovered d = PostingDiscovered.of(posting(hindi), "acme");

        assertThat(d.description()).isNull();
        byte[] wire = new EventJson().write(EventEnvelope.of(d, "poller", Clock.systemUTC()));
        assertThat(wire).hasSizeLessThan(1_000);
    }

    /** Events already on the topic carry a description; they still parse. */
    @Test
    void anEventWithADescriptionStillParses() {
        PostingDiscovered old = new PostingDiscovered(Ids.newId(), "lever", "acme", "Acme", "abc",
                "SDE 1", "https://jobs.lever.co/acme/abc", "Pune, IN", List.of("Engineering"), null,
                Instant.parse("2026-11-24T08:30:00Z"), "hash", "Java and Kafka", false);
        var json = new EventJson();

        var back = json.read(json.write(EventEnvelope.of(old, "poller", Clock.systemUTC())), PostingDiscovered.class);

        assertThat(back.payload()).isEqualTo(old);
    }
}
