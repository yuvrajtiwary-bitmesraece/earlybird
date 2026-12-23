package io.github.yuvrajtiwary.earlybird.events;

import io.github.yuvrajtiwary.earlybird.persistence.Posting;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

/**
 * A new posting to tag (topic {@code eb.jobs.discovered.v1}, key = postingId). Spec section 3.2.
 *
 * @param source            lowercase platform name, e.g. {@code greenhouse}
 * @param sourcePublishedAt null unless the platform's publish time is trustworthy
 * @param description       always null since issue #251: the enricher reads the description from the database,
 *                          its queue, and uses this event only as a doorbell. The text was most of each event, ~40 KB
 *                          an hour to Kafka that nothing read. The field stays so events already on the topic parse.
 * @param baseline          found on the board's first check (only sent if published in the last 48 h); the
 *                          matcher may offer it in "recent matches" and the digest, never as an instant alert.
 *                          Not in the spec's payload list; added with the baseline rule.
 */
public record PostingDiscovered(
        UUID postingId,
        String source,
        String boardToken,
        String company,
        String externalId,
        String title,
        String url,
        String locationRaw,
        List<String> departments,
        Instant sourcePublishedAt,
        Instant firstSeenAt,
        String contentHash,
        String description,
        boolean baseline) {

    public static PostingDiscovered of(Posting p, String boardToken) {
        return new PostingDiscovered(p.id(), p.source().name().toLowerCase(Locale.ROOT), boardToken, p.company(),
                p.externalId(), p.title(), p.url(), p.locationRaw(), p.departments(), p.sourcePublishedAt(),
                p.firstSeenAt(), p.contentHash(), null, p.baseline());
    }
}
