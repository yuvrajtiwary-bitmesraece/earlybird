package io.github.yuvrajtiwary.earlybird.persistence;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.RowCallbackHandler;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.core.namedparam.SqlParameterSource;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
public class PostingRepository {

    private static final Logger log = LoggerFactory.getLogger(PostingRepository.class);

    private static final String INSERT = """
            insert into postings (id, board_id, source, external_id, url, title, company, location_raw,
                departments, source_published_at, first_seen_at, last_seen_at, missing_count, closed_at,
                content_hash, description_z, is_repost, event_published_at, baseline)
            values (:id, :boardId, :source, :externalId, :url, :title, :company, :locationRaw,
                :departments, :sourcePublishedAt, :firstSeenAt, :lastSeenAt, :missingCount, :closedAt,
                :contentHash, :descriptionZ, :repost, :eventPublishedAt, :baseline)
            on conflict (board_id, external_id) do nothing
            """;

    private final JdbcClient jdbc;
    private final NamedParameterJdbcTemplate named;

    public PostingRepository(JdbcClient jdbc, NamedParameterJdbcTemplate named) {
        this.jdbc = jdbc;
        this.named = named;
    }

    /**
     * Inserts a newly seen posting. Returns false if this board already has a posting with the same
     * external id: the unique constraint, not a prior lookup, decides, so two concurrent ticks can't both
     * insert it.
     */
    public boolean insertIfAbsent(Posting p) {
        return jdbc.sql(INSERT).paramSource(params(p)).update() == 1;
    }

    /**
     * Batch version of {@link #insertIfAbsent}: one round trip for a whole board's new jobs.
     *
     * @return the postings that were actually inserted (the rest already existed)
     */
    public List<Posting> insertAll(List<Posting> postings) {
        if (postings.isEmpty()) {
            return List.of();
        }
        int[] counts = named.batchUpdate(INSERT,
                postings.stream().map(PostingRepository::params).toArray(SqlParameterSource[]::new));
        List<Posting> inserted = new ArrayList<>();
        for (int i = 0; i < counts.length; i++) {
            if (counts[i] == 1) {
                inserted.add(postings.get(i));
            }
        }
        return inserted;
    }

    public Optional<Posting> findById(UUID id) {
        return jdbc.sql("select * from postings where id = :id")
                .param("id", id)
                .query(PostingRepository::map)
                .optional();
    }

    public List<Posting> findByBoard(long boardId) {
        return jdbc.sql("select * from postings where board_id = :b order by first_seen_at, external_id")
                .param("b", boardId)
                .query(PostingRepository::map)
                .list();
    }

    /** Which of these external ids this board already has (open or closed). */
    public Set<String> findExternalIds(long boardId, Collection<String> externalIds) {
        if (externalIds.isEmpty()) {
            return Set.of();
        }
        return new HashSet<>(jdbc.sql("select external_id from postings where board_id = :b and external_id = any(:ids)")
                .param("b", boardId)
                .param("ids", Sql.textArray(externalIds))
                .query(String.class)
                .list());
    }

    /**
     * The external ids of a board's open postings (issue #253). A check that has no last list (the first after a
     * restart) looks up only the listed ids that aren't among these, so it no longer sends the board's whole list
     * twice. Render bills what the service sends, not what the database answers.
     */
    public List<String> findOpenExternalIds(long boardId) {
        return jdbc.sql("select external_id from postings where board_id = :b and closed_at is null")
                .param("b", boardId)
                .query(String.class)
                .list();
    }

    /**
     * Issue #176: last_seen_at is refreshed at most this often. Nothing decides anything by it, and rewriting every
     * listed job on every check was ~350,000 row updates a day.
     */
    static final Duration SEEN_REFRESH = Duration.ofDays(1);

    /**
     * Closes every open posting of a board that stopped being checked (issue #193). {@link #markListed} reopens the
     * ones still listed if it comes back.
     *
     * @return ids of the postings closed
     */
    public List<UUID> closeAllOpen(long boardId, Instant now) {
        return jdbc.sql("update postings set closed_at = :now where board_id = :b and closed_at is null returning id")
                .param("now", Sql.ts(now))
                .param("b", boardId)
                .query(UUID.class)
                .list();
    }

    /**
     * What one round of miss counting did to a board's open postings.
     *
     * @param closed     the postings it closed
     * @param stillOpen  missed postings that stay open, counting misses. While there are none, no open posting of the
     *                   board is counting misses, so the next unchanged list has nothing to mark (issue #222)
     */
    public record Misses(List<UUID> closed, int stillOpen) {

        public static final Misses NONE = new Misses(List.of(), 0);

        public Misses {
            closed = List.copyOf(closed);
        }

        /** No open posting of the board is counting misses after this round. */
        public boolean settled() {
            return stillOpen == 0;
        }
    }

    /**
     * Applies a list a board answered with, in one statement (issue #243: the ids went to the database three times
     * per changed list, about 0.8 MB an hour of the 5 GB a month Render includes; now once, and only the new ones
     * are looked up before).
     * <ul>
     *   <li>Listed jobs reset their miss counter, and a closed one that shows up again reopens (boards occasionally
     *       drop a job for a few minutes); its alerts aren't resent. Only rows that change are written (issue #176):
     *       a missed or closed job, or one whose last_seen_at is over {@link #SEEN_REFRESH} old.</li>
     *   <li>If the list is the board's whole list, its open postings that aren't listed get one more miss, and close at
     *       {@code closeAfterMisses}. A partial list (Workday's newest jobs, issue #110) closes nothing.</li>
     * </ul>
     * One statement does both, so it can't half-apply; the two never write the same row. The ids are cast where
     * they're read: {@code any((select ...))} would read the subquery as rows of arrays, not as the array.
     */
    public Misses markListed(long boardId, Collection<String> externalIds, boolean complete, Instant now,
            int closeAfterMisses) {
        return misses(jdbc.sql("""
                        with listed as (select cast(:ids as text[]) as ids),
                        seen as (
                            update postings set last_seen_at = :now, missing_count = 0, closed_at = null
                            where board_id = :b and external_id = any(cast((select ids from listed) as text[]))
                              and (missing_count <> 0 or closed_at is not null or last_seen_at < :stale)
                        ),
                        missed as (
                            update postings set missing_count = missing_count + 1,
                                closed_at = case when missing_count + 1 >= :closeAfter then :now end
                            where :complete and board_id = :b and closed_at is null
                              and not (external_id = any(cast((select ids from listed) as text[])))
                            returning id, closed_at
                        )
                        select id, closed_at is not null as closed from missed
                        """)
                .param("ids", Sql.textArray(externalIds))
                .param("now", Sql.ts(now))
                .param("stale", Sql.ts(now.minus(SEEN_REFRESH)))
                .param("b", boardId)
                .param("complete", complete)
                .param("closeAfter", closeAfterMisses));
    }

    /**
     * {@link #markListed} for a board's whole list when the caller knows the board's open postings exactly (issue
     * #255), sending only what changed instead of every listed id: {@code gone}, the open ones the list left out, and
     * {@code back}, stored ones the list has again that may be closed. Listed open postings are every open one but
     * {@code gone} (and any this check inserted, which need nothing), so the same rows change as with the whole list:
     * those reset their misses and an old last_seen_at, {@code back} reopen, and {@code gone} count a miss.
     */
    public Misses markListedChanges(long boardId, Collection<String> gone, Collection<String> back, Instant now,
            int closeAfterMisses) {
        return misses(jdbc.sql("""
                        with seen as (
                            update postings set last_seen_at = :now, missing_count = 0, closed_at = null
                            where board_id = :b
                              and ((closed_at is null and not (external_id = any(cast(:gone as text[])))
                                      and (missing_count <> 0 or last_seen_at < :stale))
                                   or (closed_at is not null and external_id = any(cast(:back as text[]))))
                        ),
                        missed as (
                            update postings set missing_count = missing_count + 1,
                                closed_at = case when missing_count + 1 >= :closeAfter then :now end
                            where board_id = :b and closed_at is null and external_id = any(cast(:gone as text[]))
                            returning id, closed_at
                        )
                        select id, closed_at is not null as closed from missed
                        """)
                .param("gone", Sql.textArray(gone))
                .param("back", Sql.textArray(back))
                .param("now", Sql.ts(now))
                .param("stale", Sql.ts(now.minus(SEEN_REFRESH)))
                .param("b", boardId)
                .param("closeAfter", closeAfterMisses));
    }

    /**
     * A 304 (issue #201): the board's list is the one read last time, so the open jobs it already left out are missing
     * once more. Without this, a removed job waited for the board's next real change to close, and a board that
     * emptied never closed its jobs.
     */
    public Misses markStillMissing(long boardId, Instant now, int closeAfterMisses) {
        return misses(jdbc.sql("""
                        with missed as (
                            update postings set missing_count = missing_count + 1,
                                closed_at = case when missing_count + 1 >= :closeAfter then :now end
                            where board_id = :b and closed_at is null and missing_count > 0
                            returning id, closed_at
                        )
                        select id, closed_at is not null as closed from missed
                        """)
                .param("closeAfter", closeAfterMisses)
                .param("now", Sql.ts(now))
                .param("b", boardId));
    }

    private static Misses misses(JdbcClient.StatementSpec statement) {
        List<UUID> closed = new ArrayList<>();
        int[] stillOpen = {0};
        statement.query((RowCallbackHandler) rs -> {
            if (rs.getBoolean("closed")) {
                closed.add(rs.getObject("id", UUID.class));
            } else {
                stillOpen[0]++;
            }
        });
        return new Misses(closed, stillOpen[0]);
    }

    /**
     * Content hashes from this set on a posting still open, or open at some point since {@code since} (repost
     * detection). Issue #190: "first seen since" missed the reposts that matter most: a job open for over a month,
     * closed and posted again under a new id to bump it up the list, which went out as a new job.
     */
    public Set<String> findHashesSeenSince(Collection<String> hashes, Instant since) {
        if (hashes.isEmpty()) {
            return Set.of();
        }
        return new HashSet<>(jdbc.sql("""
                        select distinct content_hash from postings
                        where content_hash = any(:hashes) and (closed_at is null or closed_at >= :since)
                        """)
                .param("hashes", Sql.textArray(hashes))
                .param("since", Sql.ts(since))
                .query(String.class)
                .list());
    }

    /**
     * Claims up to {@code limit} postings that still need tagging (they keep a description until tagged),
     * newest first so fresh jobs aren't stuck behind a backlog. A claim is a lease: rows claimed more than
     * {@code lease} ago (a worker that died) can be claimed again. {@code skip locked} lets several workers
     * claim at once without waiting on each other or taking the same rows.
     */
    public List<Posting> claimUntagged(int limit, Instant now, java.time.Duration lease, Instant notBefore) {
        return jdbc.sql("""
                        with claimable as (
                            select id from postings
                            where (description_z is not null or description_text is not null)
                              and coalesce(catch_up_at, first_seen_at) >= :notBefore
                              and (tag_claimed_at is null or tag_claimed_at < :leaseExpired)
                            order by first_seen_at desc
                            limit :limit
                            for update skip locked
                        )
                        update postings p set tag_claimed_at = :now
                        from claimable c where p.id = c.id
                        returning p.*
                        """)
                .param("notBefore", Sql.ts(notBefore))
                .param("leaseExpired", Sql.ts(now.minus(lease)))
                .param("limit", limit)
                .param("now", Sql.ts(now))
                .query(PostingRepository::map)
                .list();
    }

    /**
     * An older open job that catch-up will fetch a description for (issue #14), with what its board listed, so a
     * platform that describes a job from its link alone needn't list the board again (issue #241).
     */
    public record CatchUpCandidate(UUID postingId, long boardId, String externalId, String title, String url,
            String locationRaw) {}

    /**
     * Open jobs that were never tagged because they were already up on their board's first check, located in
     * India ({@code locationPattern}, a case-insensitive Postgres regex), published since {@code publishedSince}
     * or undated (Lever has no publish time). Newest first, at most {@code limit}.
     */
    public List<CatchUpCandidate> catchUpCandidates(String locationPattern, Instant publishedSince, int limit) {
        return jdbc.sql("""
                        select p.id, p.board_id, p.external_id, p.title, p.url, p.location_raw from postings p
                        where p.closed_at is null and not p.is_repost
                          and p.description_z is null and p.description_text is null and p.catch_up_at is null
                          and p.location_raw ~* :pattern
                          and (p.source_published_at is null or p.source_published_at >= :since)
                          and not exists (select 1 from posting_tags t where t.posting_id = p.id)
                        order by coalesce(p.source_published_at, p.first_seen_at) desc
                        limit :limit
                        """)
                .param("pattern", locationPattern)
                .param("since", Sql.ts(publishedSince))
                .param("limit", limit)
                .query((rs, row) -> new CatchUpCandidate(rs.getObject("id", UUID.class), rs.getLong("board_id"),
                        rs.getString("external_id"), rs.getString("title"), rs.getString("url"),
                        rs.getString("location_raw")))
                .list();
    }

    /** Stores a caught-up description, which puts the job in the tagging queue. False if it changed meanwhile. */
    public boolean fillCatchUpDescription(UUID postingId, String description, Instant now) {
        return jdbc.sql("""
                        update postings set description_z = :d, catch_up_at = :now
                        where id = :id and description_z is null and description_text is null and catch_up_at is null
                        """)
                .param("d", PackedText.pack(description), Types.BINARY)
                .param("now", Sql.ts(now))
                .param("id", postingId)
                .update() == 1;
    }

    /** Tagged: the description has served its purpose (we never republish job text) and the lease ends. */
    public void finishTagging(UUID id) {
        jdbc.sql("update postings set description_z = null, description_text = null, tag_claimed_at = null where id = :id")
                .param("id", id)
                .update();
    }

    public int countUntagged(Instant notBefore) {
        return jdbc.sql("""
                        select count(*) from postings
                        where (description_z is not null or description_text is not null)
                          and coalesce(catch_up_at, first_seen_at) >= :since
                        """)
                .param("since", Sql.ts(notBefore))
                .query(Integer.class)
                .single();
    }

    /** A posting whose PostingDiscovered never reached the bus, with its board's token (part of the event). */
    public record Unpublished(Posting posting, String boardToken) {}

    /**
     * Outbox-lite: postings first seen in [{@code seenAfter}, {@code seenBefore}) that still wait to be tagged and
     * whose PostingDiscovered the bus never accepted, oldest first. Postings already tagged are left out: their
     * event would announce work that is done.
     */
    public List<Unpublished> findUnpublished(Instant seenBefore, Instant seenAfter, int limit) {
        return jdbc.sql("""
                        select p.*, b.token as board_token
                        from postings p join boards b on b.id = p.board_id
                        where p.event_published_at is null and (p.description_z is not null or p.description_text is not null)
                          and p.first_seen_at < :before and p.first_seen_at >= :after
                        order by p.first_seen_at
                        limit :limit
                        """)
                .param("before", Sql.ts(seenBefore))
                .param("after", Sql.ts(seenAfter))
                .param("limit", limit)
                .query((rs, row) -> new Unpublished(map(rs, row), rs.getString("board_token")))
                .list();
    }

    /** Outbox-lite: called only after the event bus accepted the PostingDiscovered events. */
    public int markPublished(Collection<UUID> ids, Instant now) {
        if (ids.isEmpty()) {
            return 0;
        }
        return jdbc.sql("update postings set event_published_at = :now where id = any(cast(:ids as uuid[]))")
                .param("now", Sql.ts(now))
                .param("ids", ids.stream().map(UUID::toString).toArray(String[]::new))
                .update();
    }

    private static SqlParameterSource params(Posting p) {
        return new MapSqlParameterSource()
                .addValue("id", p.id())
                .addValue("boardId", p.boardId())
                .addValue("source", Sql.db(p.source()))
                .addValue("externalId", p.externalId())
                .addValue("url", p.url())
                .addValue("title", p.title())
                .addValue("company", p.company())
                .addValue("locationRaw", p.locationRaw())
                .addValue("departments", Sql.textArray(p.departments()))
                .addValue("sourcePublishedAt", Sql.ts(p.sourcePublishedAt()))
                .addValue("firstSeenAt", Sql.ts(p.firstSeenAt()))
                .addValue("lastSeenAt", Sql.ts(p.lastSeenAt()))
                .addValue("missingCount", p.missingCount())
                .addValue("closedAt", Sql.ts(p.closedAt()))
                .addValue("contentHash", p.contentHash())
                .addValue("descriptionZ", PackedText.pack(p.descriptionText()), Types.BINARY)
                .addValue("repost", p.repost())
                .addValue("eventPublishedAt", Sql.ts(p.eventPublishedAt()))
                .addValue("baseline", p.baseline());
    }

    /**
     * A queued posting's description: packed (issue #253), or as text when an instance from before that wrote it
     * during a deploy. A packed one that can't be read is left out (the job is tagged from its title and location)
     * rather than failing every query that reads the row, which would stop the tagging queue.
     */
    private static String description(ResultSet rs) throws SQLException {
        byte[] packed = rs.getBytes("description_z");
        if (packed == null) {
            return rs.getString("description_text");
        }
        try {
            return PackedText.unpack(packed);
        } catch (IllegalArgumentException e) {
            log.warn("Posting {}: stored description unreadable ({}); tagging it without one",
                    rs.getObject("id", UUID.class), e.getMessage());
            return null;
        }
    }

    static Posting map(ResultSet rs, int row) throws SQLException {
        return new Posting(
                rs.getObject("id", UUID.class),
                rs.getLong("board_id"),
                Sql.enumOf(Source.class, rs.getString("source")),
                rs.getString("external_id"),
                rs.getString("url"),
                rs.getString("title"),
                rs.getString("company"),
                rs.getString("location_raw"),
                Sql.list(rs, "departments"),
                Sql.instant(rs, "source_published_at"),
                Sql.instant(rs, "first_seen_at"),
                Sql.instant(rs, "last_seen_at"),
                rs.getInt("missing_count"),
                Sql.instant(rs, "closed_at"),
                rs.getString("content_hash"),
                description(rs),
                rs.getBoolean("is_repost"),
                Sql.instant(rs, "event_published_at"),
                rs.getBoolean("baseline"));
    }
}
