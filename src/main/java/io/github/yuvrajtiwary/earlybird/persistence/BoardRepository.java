package io.github.yuvrajtiwary.earlybird.persistence;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
public class BoardRepository {

    private static final int MAX_ERROR_LENGTH = 500;

    private final JdbcClient jdbc;

    public BoardRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** Adds a board unless (source, token) already exists. Safe to run on every startup (seed loading). */
    public boolean insertIfAbsent(Source source, String token, String company) {
        return jdbc.sql("""
                        insert into boards (source, token, company, check_interval_s)
                        values (:source, :token, :company, :interval)
                        on conflict (source, token) do nothing
                        """)
                .param("source", Sql.db(source))
                .param("interval", source.checkIntervalSeconds())
                .param("token", token)
                .param("company", company)
                .update() == 1;
    }

    /**
     * Sets the company's website domain (for its logo) when it differs from what's stored. Run with seed loading,
     * so a domain added or fixed in the seed file reaches boards that already exist.
     */
    public boolean updateDomain(Source source, String token, String domain) {
        return jdbc.sql("""
                        update boards set domain = cast(:domain as text)
                        where source = :source and token = :token and domain is distinct from cast(:domain as text)
                        """)
                .param("source", Sql.db(source))
                .param("token", token)
                .param("domain", domain)
                .update() == 1;
    }

    /** A board as seed loading compares it with the seed file: its key and website domain (null if none). */
    public record Stored(Source source, String token, String domain) {}

    /**
     * Every board's key and domain, enabled or not, so seed loading writes only boards that are new or whose domain
     * changed (issue #247). Reading them is data coming in, which Render doesn't bill; writing all ~1,200 seed boards
     * on every start was ~2,300 statements, about 0.35 MB going out.
     */
    public List<Stored> findAllStored() {
        return jdbc.sql("select source, token, domain from boards")
                .query((rs, row) -> new Stored(Sql.enumOf(Source.class, rs.getString("source")), rs.getString("token"),
                        rs.getString("domain")))
                .list();
    }

    public Optional<Board> findById(long id) {
        return jdbc.sql("select * from boards where id = :id").param("id", id).query(BoardRepository::map).optional();
    }

    public Optional<Board> find(Source source, String token) {
        return jdbc.sql("select * from boards where source = :source and token = :token")
                .param("source", Sql.db(source))
                .param("token", token)
                .query(BoardRepository::map)
                .optional();
    }

    /** Boards that may fail this many checks in a row before they are switched off (spec section 8). */
    public static final int DISABLE_AFTER_FAILURES = 20;
    /** However often a board fails, it's retried at least hourly until it's disabled. */
    public static final int MAX_BACKOFF_SECONDS = 3600;

    /**
     * Enabled boards whose next check is due. A board checked at 10:00:05 is due again at 10:03:05, so up to 30 s
     * early counts as due: otherwise a tick at 10:03:00 would skip it and a 3-minute board would be checked every 6.
     */
    public List<Board> findDue(Instant now) {
        return findDue(now, Integer.MAX_VALUE);
    }

    /** At most {@code limit} due boards in all, those waiting longest first (issue #18). */
    public List<Board> findDue(Instant now, int limit) {
        return jdbc.sql("""
                        select * from boards
                        where enabled and (next_check_at is null or next_check_at <= :soon)
                        order by next_check_at nulls first, id
                        limit :limit
                        """)
                .param("soon", Sql.ts(now.plusSeconds(30)))
                .param("limit", limit)
                .query(BoardRepository::map)
                .list();
    }

    /**
     * Issue #155: never-checked Workday boards one tick may take on. All Workday calls share one slot a second, and
     * a first check reads a whole India list plus a call per recent job, up to ~100 calls. More than one would hold
     * the tick's few check slots for minutes and spend the calls Workday accepts on new boards, ahead of the regular
     * checks of boards already watched.
     */
    public static final int WORKDAY_FIRST_CHECKS_PER_TICK = 1;

    /**
     * Due boards: at most {@code limit} that have been checked before, plus at most {@code firstChecks} that never
     * have (issue #28), each group longest-waiting first. A first check downloads every job with its description,
     * so when discovery adds hundreds of boards at once they spread over many ticks, and boards already watched
     * keep their places. Of the never-checked boards, at most {@value #WORKDAY_FIRST_CHECKS_PER_TICK} is a Workday
     * board (issue #155); the others wait their turn without taking places from other sources' new boards. That turn
     * goes to the newest Workday board, and stays with it while Workday's pauses defer it (issue #167): a company added
     * on its own, because a user's applications there never reached them, gets in at Workday's first quiet moment
     * instead of behind a batch of hundreds.
     *
     * <p>The never-checked boards come first in the list, and a tick starts its checks in list order (issue #172):
     * otherwise the tick's regular Workday checks drew a 429 before the Workday first check started, and that board
     * met the pause on every turn.
     */
    public List<Board> findDue(Instant now, int limit, int firstChecks) {
        return jdbc.sql("""
                        (select * from boards
                         where enabled and last_success_at is null
                           and (next_check_at is null or next_check_at <= :soon)
                           and (source <> :workday or id in (
                                select id from boards
                                where enabled and last_success_at is null and source = :workday
                                  and (next_check_at is null or next_check_at <= :soon)
                                order by created_at desc, id
                                limit :workdayFirstChecks))
                         order by next_check_at nulls first, id
                         limit :firstChecks)
                        union all
                        (select * from boards
                         where enabled and last_success_at is not null
                           and (next_check_at is null or next_check_at <= :soon)
                         order by next_check_at nulls first, id
                         limit :limit)
                        """)
                .param("soon", Sql.ts(now.plusSeconds(30)))
                .param("limit", limit)
                .param("firstChecks", firstChecks)
                .param("workday", Sql.db(Source.WORKDAY))
                .param("workdayFirstChecks", WORKDAY_FIRST_CHECKS_PER_TICK)
                .query(BoardRepository::map)
                .list();
    }

    /**
     * An enabled board and what checking it has been worth lately (issue #243): the jobs users want that it posted.
     *
     * @param relevant    tech jobs in India or remote first seen in the window, open or closed since: not a first
     *                    check's baseline, not a repost, tagged with a tech role or not tagged yet (tagging takes a
     *                    minute or two)
     * @param fresher     those of them that are fresher-friendly, internships, or junior, new-grad or intern level
     * @param openFresher a tech job of that kind in India or remote is open on the board now (issue #100; a job
     *                    from the first check counts, so a board is valued for its entry-level hiring from day one)
     */
    public record BoardValue(long id, Source source, int checkIntervalS, Instant createdAt, int relevant, int fresher,
            boolean openFresher) {}

    /**
     * Every enabled board with its value since {@code since} (see {@link BoardValue}). Locations match
     * {@code location}, a Postgres regex matched case-insensitively.
     */
    public List<BoardValue> values(Instant since, String location) {
        return jdbc.sql("""
                        select b.id, b.source, b.check_interval_s, b.created_at,
                               coalesce(v.relevant, 0) as relevant, coalesce(v.fresher, 0) as fresher,
                               o.board_id is not null as open_fresher
                        from boards b
                        left join (select p.board_id, count(*) as relevant,
                                          count(*) filter (where t.fresher_friendly
                                                           or t.employment_type = 'internship'
                                                           or t.seniority in ('intern', 'new_grad', 'junior')) as fresher
                                   from postings p
                                   left join posting_tags t on t.posting_id = p.id
                                   where not p.baseline and not p.is_repost and p.first_seen_at >= :since
                                     and p.location_raw ~* :location
                                     and (t.role_category is null or t.role_category <> 'other')
                                   group by p.board_id) v
                               on v.board_id = b.id
                        left join (select distinct p.board_id from postings p
                                   join posting_tags t on t.posting_id = p.id
                                   where p.closed_at is null and t.role_category <> 'other'
                                     and (t.fresher_friendly or t.employment_type = 'internship'
                                          or t.seniority in ('intern', 'new_grad', 'junior'))
                                     and p.location_raw ~* :location) o
                               on o.board_id = b.id
                        where b.enabled
                        order by b.id
                        """)
                .param("since", Sql.ts(since))
                .param("location", location)
                .query((rs, row) -> new BoardValue(rs.getLong("id"), Sql.enumOf(Source.class, rs.getString("source")),
                        rs.getInt("check_interval_s"), Sql.instant(rs, "created_at"), rs.getInt("relevant"),
                        rs.getInt("fresher"), rs.getBoolean("open_fresher")))
                .list();
    }

    /**
     * Stores new check intervals (issue #18) and returns how many boards changed. When a board's interval gets
     * shorter and it isn't failing, its next check moves forward to its last check plus the new interval, so a
     * board that just turned hot doesn't wait out its old, longer interval. A failing board keeps its backoff.
     * Issue #243: one statement however many boards and intervals change.
     */
    public int setIntervals(Map<Long, Integer> intervals, Instant now) {
        if (intervals.isEmpty()) {
            return 0;
        }
        List<Map.Entry<Long, Integer>> entries = List.copyOf(intervals.entrySet());
        return jdbc.sql("""
                        update boards b set check_interval_s = v.interval,
                            next_check_at = case
                                when v.interval < b.check_interval_s and b.consecutive_failures = 0
                                then least(b.next_check_at,
                                           coalesce(b.last_checked_at, :now) + make_interval(secs => v.interval))
                                else b.next_check_at end
                        from unnest(cast(:ids as bigint[]), cast(:intervals as int[])) as v(id, interval)
                        where b.id = v.id and b.check_interval_s <> v.interval
                        """)
                .param("now", Sql.ts(now))
                .param("ids", entries.stream().mapToLong(Map.Entry::getKey).toArray())
                .param("intervals", entries.stream().mapToInt(Map.Entry::getValue).toArray())
                .update();
    }

    public List<Board> findDisabled() {
        return jdbc.sql("select * from boards where not enabled order by id").query(BoardRepository::map).list();
    }

    /**
     * A disabled board answered again: back to checks from the next tick. Issue #190: its next check is a first check
     * again (a baseline), since the jobs posted while it was off aren't new: only those published in the last 48
     * hours go out. A regular check sent every one of them as found minutes ago, days or weeks late.
     */
    public void reEnable(long id, Instant now) {
        jdbc.sql("""
                        update boards set enabled = true, consecutive_failures = 0, consecutive_empty_checks = 0,
                            last_error = null, next_check_at = :now, last_success_at = null, etag = null
                        where id = :id
                        """)
                .param("now", Sql.ts(now)).param("id", id).update();
    }

    public List<Board> findEnabled() {
        return jdbc.sql("select * from boards where enabled order by id").query(BoardRepository::map).list();
    }

    /** How many boards are on, and how many of those are failing. */
    public record Health(int enabled, int failing) {}

    /**
     * Issue #176: the two counts in one row. Every tick used to load all ~1,160 enabled boards just to count them,
     * about 2.7 GB a month of Supabase's 5 GB egress.
     */
    public Health health() {
        return jdbc.sql("""
                        select count(*) as enabled, count(*) filter (where consecutive_failures > 0) as failing
                        from boards where enabled
                        """)
                .query((rs, row) -> new Health(rs.getInt("enabled"), rs.getInt("failing")))
                .single();
    }

    /** A full, believed response: resets the failure counters and remembers the job count and ETag. */
    public void recordSuccess(long id, Instant now, int jobCount, String etag) {
        jdbc.sql("""
                        update boards set last_checked_at = :now, last_success_at = :now, consecutive_failures = 0,
                            consecutive_empty_checks = 0, last_error = null, last_job_count = :jobCount, etag = :etag,
                            next_check_at = :now + make_interval(secs => check_interval_s)
                        where id = :id
                        """)
                .param("now", Sql.ts(now))
                .param("jobCount", jobCount)
                .param("etag", etag)
                .param("id", id)
                .update();
    }

    /** 304 Not Modified: the board answered, nothing changed. */
    public void recordNotModified(long id, Instant now) {
        jdbc.sql("""
                        update boards set last_checked_at = :now, last_success_at = :now, consecutive_failures = 0,
                            consecutive_empty_checks = 0, last_error = null,
                            next_check_at = :now + make_interval(secs => check_interval_s)
                        where id = :id
                        """)
                .param("now", Sql.ts(now))
                .param("id", id)
                .update();
    }

    /**
     * The check wasn't made: its source is pausing after a 429 until {@code until} (issue #124). The board is due
     * again then. Its failure count, last error and last check stay as they were, since nothing was asked.
     */
    public void recordDeferred(long id, Instant until) {
        jdbc.sql("update boards set next_check_at = :until where id = :id")
                .param("until", Sql.ts(until))
                .param("id", id)
                .update();
    }

    /**
     * A check the board answered with nothing new to store (issue #222): its unchanged list ({@code listed}, whose
     * job count and ETag are kept, as {@link #recordSuccess} keeps them) or a 304 (as {@link #recordNotModified}).
     */
    public record Answered(long id, Instant at, boolean listed, int jobCount, String etag) {

        public static Answered listed(long id, Instant at, int jobCount, String etag) {
            return new Answered(id, at, true, jobCount, etag);
        }

        public static Answered notModified(long id, Instant at) {
            return new Answered(id, at, false, 0, null);
        }
    }

    /**
     * Writes many answered checks in one statement (issue #222). One statement per board was most of the app's
     * outbound traffic on Render's free plan: about 2,400 board writes an hour, each a round trip of its own.
     */
    public void recordAnswered(List<Answered> checks) {
        if (checks.isEmpty()) {
            return;
        }
        jdbc.sql("""
                        update boards b set last_checked_at = v.at, last_success_at = v.at, consecutive_failures = 0,
                            consecutive_empty_checks = 0, last_error = null,
                            last_job_count = case when v.listed then v.job_count else b.last_job_count end,
                            etag = case when v.listed then v.etag else b.etag end,
                            next_check_at = v.at + make_interval(secs => b.check_interval_s)
                        from unnest(cast(:ids as bigint[]), cast(:ats as timestamptz[]), cast(:listed as boolean[]),
                                    cast(:jobCounts as int[]), cast(:etags as text[]))
                             as v(id, at, listed, job_count, etag)
                        where b.id = v.id
                        """)
                .param("ids", checks.stream().mapToLong(Answered::id).toArray())
                .param("ats", checks.stream().map(c -> c.at().toString()).toArray(String[]::new))
                .param("listed", listed(checks))
                .param("jobCounts", checks.stream().mapToInt(Answered::jobCount).toArray())
                .param("etags", checks.stream().map(Answered::etag).toArray(String[]::new))
                .update();
    }

    private static boolean[] listed(List<Answered> checks) {
        boolean[] listed = new boolean[checks.size()];
        for (int i = 0; i < listed.length; i++) {
            listed[i] = checks.get(i).listed();
        }
        return listed;
    }

    /** {@link #recordDeferred(long, Instant)} for many boards in one statement (issue #222). */
    public void recordDeferred(Map<Long, Instant> untilByBoard) {
        if (untilByBoard.isEmpty()) {
            return;
        }
        List<Map.Entry<Long, Instant>> entries = List.copyOf(untilByBoard.entrySet());
        jdbc.sql("""
                        update boards b set next_check_at = v.until
                        from unnest(cast(:ids as bigint[]), cast(:untils as timestamptz[])) as v(id, until)
                        where b.id = v.id
                        """)
                .param("ids", entries.stream().mapToLong(Map.Entry::getKey).toArray())
                .param("untils", entries.stream().map(e -> e.getValue().toString()).toArray(String[]::new))
                .update();
    }

    /**
     * The check failed (HTTP error, timeout, unreadable response). Backoff: the n-th failure in a row waits
     * interval × 2^(n-1), at most an hour (3, 6, 12, 24, 48, 60 min…); the 20th in a row disables the board.
     *
     * @return true if this failure disabled the board
     */
    public boolean recordFailure(long id, Instant now, String error) {
        return jdbc.sql("""
                        update boards set last_checked_at = :now, consecutive_failures = consecutive_failures + 1,
                            last_error = :error, next_check_at = :now + make_interval(secs => least(:maxBackoff,
                                check_interval_s * power(2, least(consecutive_failures, 10))::int)),
                            enabled = consecutive_failures + 1 < :disableAfter
                        where id = :id
                        returning not enabled
                        """)
                .param("now", Sql.ts(now))
                .param("error", truncate(error))
                .param("maxBackoff", MAX_BACKOFF_SECONDS)
                .param("disableAfter", DISABLE_AFTER_FAILURES)
                .param("id", id)
                .query(Boolean.class)
                .optional().orElse(false);
    }

    /**
     * A 429 (issue #226): counted and backed off like {@link #recordFailure}, but never the failure that turns the
     * board off. Workday's limit is on our address across all its sites, so the board that met it had done nothing
     * wrong, and turning it off closed all its jobs and made its next check a baseline that announces nothing
     * (Cushman &amp; Wakefield, 2026-12-19). The count stops one short of {@value #DISABLE_AFTER_FAILURES}, so a board
     * that's really gone still stops at its next other failure, and the backoff stays at most an hour.
     */
    public void recordRateLimited(long id, Instant now, String error) {
        jdbc.sql("""
                        update boards set last_checked_at = :now,
                            consecutive_failures = least(consecutive_failures + 1, :most),
                            last_error = :error, next_check_at = :now + make_interval(secs => least(:maxBackoff,
                                check_interval_s * power(2, least(consecutive_failures, 10))::int))
                        where id = :id
                        """)
                .param("now", Sql.ts(now))
                .param("most", DISABLE_AFTER_FAILURES - 1)
                .param("error", truncate(error))
                .param("maxBackoff", MAX_BACKOFF_SECONDS)
                .param("id", id)
                .update();
    }

    /**
     * A board that had jobs answered "0 jobs": counted as a failure (same backoff) and ignored until it repeats
     * 3 times.
     *
     * @return true if this disabled the board
     */
    public boolean recordSuspiciousEmpty(long id, Instant now, String error) {
        return jdbc.sql("""
                        update boards set last_checked_at = :now, consecutive_failures = consecutive_failures + 1,
                            consecutive_empty_checks = consecutive_empty_checks + 1, last_error = :error,
                            next_check_at = :now + make_interval(secs => least(:maxBackoff,
                                check_interval_s * power(2, least(consecutive_failures, 10))::int)),
                            enabled = consecutive_failures + 1 < :disableAfter
                        where id = :id
                        returning not enabled
                        """)
                .param("now", Sql.ts(now))
                .param("error", truncate(error))
                .param("maxBackoff", MAX_BACKOFF_SECONDS)
                .param("disableAfter", DISABLE_AFTER_FAILURES)
                .param("id", id)
                .query(Boolean.class)
                .optional().orElse(false);
    }

    private static String truncate(String error) {
        return error == null || error.length() <= MAX_ERROR_LENGTH ? error : error.substring(0, MAX_ERROR_LENGTH);
    }

    static Board map(ResultSet rs, int row) throws SQLException {
        return new Board(
                rs.getLong("id"),
                Sql.enumOf(Source.class, rs.getString("source")),
                rs.getString("token"),
                rs.getString("company"),
                rs.getBoolean("enabled"),
                rs.getInt("check_interval_s"),
                Sql.instant(rs, "next_check_at"),
                Sql.instant(rs, "last_checked_at"),
                Sql.instant(rs, "last_success_at"),
                rs.getInt("consecutive_failures"),
                rs.getString("last_error"),
                Sql.intOrNull(rs, "last_job_count"),
                Sql.instant(rs, "created_at"),
                rs.getInt("consecutive_empty_checks"),
                rs.getString("etag"));
    }
}
