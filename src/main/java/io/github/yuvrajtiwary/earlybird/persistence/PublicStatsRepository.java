package io.github.yuvrajtiwary.earlybird.persistence;

import java.time.Instant;
import java.time.LocalDate;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/**
 * Everything the public website shows (spec 3.12, 3.13), as read-only SQL. Baseline postings (jobs that were
 * already on a board when it was first checked) are never counted as "new". Days are India days.
 *
 * <p>Latency follows spec 3.13 and only counts instant alerts sent within an hour of the posting being found:
 * "recent matches" sent after onboarding are for postings up to two days old, and would make delivery look
 * slow when nothing was.
 */
@Repository
public class PublicStatsRepository {

    /** Instant alerts sent soon after the posting was found: the ones latency is about. */
    private static final String TIMELY_ALERTS = """
            from alerts a join postings p on p.id = a.posting_id
            where a.mode = 'instant' and a.status = 'sent' and a.sent_at >= :since and a.sent_at < :until
              and a.created_at - p.first_seen_at < interval '1 hour'
            """;

    private final JdbcClient jdbc;

    public PublicStatsRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public int enabledBoards() {
        return jdbc.sql("select count(*) from boards where enabled").query(Integer.class).single();
    }

    /** New postings found since {@code since}; a job posted again under a new id isn't new (issue #193). */
    public int newPostingsSince(Instant since) {
        return jdbc.sql("select count(*) from postings where not baseline and not is_repost and first_seen_at >= :since")
                .param("since", Sql.ts(since)).query(Integer.class).single();
    }

    /**
     * Open postings that the tagger placed in one of {@code roles}, the tech ones (issue #98). Baseline postings
     * and reposts aren't counted, as everywhere on the site.
     */
    public int openPostingsIn(Collection<String> roles) {
        return jdbc.sql("""
                        select count(*) from postings p join posting_tags t on t.posting_id = p.id
                        where not p.baseline and not p.is_repost and p.closed_at is null
                          and t.role_category = any(cast(:roles as text[]))
                        """)
                .param("roles", Sql.textArray(roles)).query(Integer.class).single();
    }

    public int alertsSentSince(Instant since) {
        return jdbc.sql("select count(*) from alerts where sent_at >= :since")
                .param("since", Sql.ts(since)).query(Integer.class).single();
    }

    /** p50 and p95 in seconds; null when there's no data. */
    public record Percentiles(Double p50, Double p95, int count) {}

    /** delivery_lag = sent_at − first_seen_at (spec 3.13). */
    public Percentiles deliveryLag(Instant since, Instant until) {
        return percentiles("extract(epoch from a.sent_at - p.first_seen_at)", "", since, until);
    }

    /**
     * published_to_alert = sent_at − source_published_at, for platforms whose publish time is trustworthy
     * (Lever's is null); negative values and over 7 days are ignored (spec 3.13). Issue #190: not Workday, whose
     * "Posted Today" or "Posted 3 Days Ago" is the check time less whole days, so it read as about a minute or a
     * day or more, whatever the real wait.
     */
    public Percentiles publishedToAlert(Instant since, Instant until) {
        return percentiles("extract(epoch from a.sent_at - p.source_published_at)",
                " and p.source_published_at is not null and p.source not in ('workday', 'zoho')"
                        + " and a.sent_at >= p.source_published_at"
                        + " and a.sent_at - p.source_published_at <= interval '7 days'", since, until);
    }

    private Percentiles percentiles(String seconds, String extra, Instant since, Instant until) {
        return jdbc.sql("select percentile_cont(0.5) within group (order by " + seconds + ") as p50, "
                        + "percentile_cont(0.95) within group (order by " + seconds + ") as p95, count(*) as n "
                        + TIMELY_ALERTS + extra)
                .param("since", Sql.ts(since)).param("until", Sql.ts(until))
                .query((rs, row) -> new Percentiles(Sql.dbl(rs, "p50"), Sql.dbl(rs, "p95"), rs.getInt("n")))
                .single();
    }

    /** New postings per India day, from {@code since}; days without any are absent. */
    public Map<LocalDate, Integer> postingsPerDay(Instant since) {
        return perDay("select (first_seen_at at time zone 'Asia/Kolkata')::date as d, count(*) as n from postings"
                + " where not baseline and not is_repost and first_seen_at >= :since group by 1", since);
    }

    /** Alerts sent per India day, from {@code since}. */
    public Map<LocalDate, Integer> alertsPerDay(Instant since) {
        return perDay("select (sent_at at time zone 'Asia/Kolkata')::date as d, count(*) as n from alerts"
                + " where sent_at >= :since group by 1", since);
    }

    private Map<LocalDate, Integer> perDay(String sql, Instant since) {
        Map<LocalDate, Integer> out = new TreeMap<>();
        jdbc.sql(sql).param("since", Sql.ts(since))
                .query((rs, row) -> out.put(rs.getObject("d", LocalDate.class), rs.getInt("n"))).list();
        return out;
    }

    public record Relevance(int relevant, int notRelevant) {}

    public Relevance relevance(Instant since, Instant until) {
        return jdbc.sql("""
                        select count(*) filter (where feedback = 'relevant') as r,
                               count(*) filter (where feedback = 'not_relevant') as nr
                        from alerts where feedback_at >= :since and feedback_at < :until
                        """)
                .param("since", Sql.ts(since)).param("until", Sql.ts(until))
                .query((rs, row) -> new Relevance(rs.getInt("r"), rs.getInt("nr"))).single();
    }

    public record Count(String name, int count) {}

    /** Companies with the most new postings since {@code since}. */
    public List<Count> topCompanies(Instant since, Instant until, int limit) {
        return jdbc.sql("""
                        select company as name, count(*) as n from postings
                        where not baseline and not is_repost and first_seen_at >= :since and first_seen_at < :until
                        group by company order by n desc, company limit :limit
                        """)
                .param("since", Sql.ts(since)).param("until", Sql.ts(until)).param("limit", limit)
                .query((rs, row) -> new Count(rs.getString("name"), rs.getInt("n"))).list();
    }

    /** Skills most asked for in fresher-friendly postings found since {@code since}. */
    public List<Count> topFresherSkills(Instant since, Instant until, int limit) {
        return jdbc.sql("""
                        select skill as name, count(*) as n
                        from posting_tags t join postings p on p.id = t.posting_id, unnest(t.skills) as skill
                        where t.fresher_friendly and not p.baseline and p.first_seen_at >= :since and p.first_seen_at < :until
                        group by skill order by n desc, skill limit :limit
                        """)
                .param("since", Sql.ts(since)).param("until", Sql.ts(until)).param("limit", limit)
                .query((rs, row) -> new Count(rs.getString("name"), rs.getInt("n"))).list();
    }

    /** A row of /live: the posting, its tags once tagged, and its board's company domain (for the logo). */
    /** @param skills the skills the tagger found in the posting, empty when untagged */
    public record LivePosting(UUID id, String company, String title, String location, String url,
            Instant firstSeenAt, String role, String seniority, String workMode, Double minYears, Double maxYears,
            String domain, List<String> skills) {}

    /**
     * What /live and the home page filter on (issue #94); null or false means any.
     *
     * @param roles           role categories (database values), or null for every posting, tagged or not
     * @param locationPattern a Postgres {@code ~*} regex the location must match, such as catch-up's India rule
     * @param seniorities     tagged seniority levels (database values, e.g. {@code senior}), or null for any
     * @param text            words the title or the company must contain, case-insensitively
     */
    public record LiveQuery(Collection<String> roles, String locationPattern, boolean remote, boolean fresherFriendly,
            boolean internship, Collection<String> seniorities, String text) {

        public static LiveQuery role(String role) {
            return new LiveQuery(role == null ? null : List.of(role), null, false, false, false, null, null);
        }
    }

    /** The newest open postings, optionally of one role (database value, e.g. {@code backend}). */
    public List<LivePosting> latest(String role, int limit) {
        return latest(LiveQuery.role(role), limit);
    }

    /**
     * The newest open postings that match {@code query}. Walks the newest postings through the first_seen_at index
     * and stops at {@code limit}, so a common filter reads a few hundred rows and a rare one at most the open ones.
     */
    public List<LivePosting> latest(LiveQuery query, int limit) {
        return latest(query, limit, 0);
    }

    /** Like {@link #latest(LiveQuery, int)}, skipping the {@code offset} newest: /live's older pages (issue #169). */
    public List<LivePosting> latest(LiveQuery query, int limit, int offset) {
        String like = query.text() == null ? null
                : "%" + query.text().replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%";
        return jdbc.sql("""
                        select p.id, p.company, p.title, p.location_raw, p.url, p.first_seen_at,
                               t.role_category, t.seniority, t.work_mode, t.min_years, t.max_years, t.skills,
                               b.domain
                        from postings p
                        left join posting_tags t on t.posting_id = p.id
                        left join boards b on b.id = p.board_id
                        where not p.baseline and not p.is_repost and p.closed_at is null
                          and (cast(:roles as text[]) is null or t.role_category = any(cast(:roles as text[])))
                          and (cast(:location as text) is null or p.location_raw ~* cast(:location as text))
                          and (not :remote or t.work_mode = 'remote')
                          and (not :fresher or t.fresher_friendly)
                          and (not :internship or t.employment_type = 'internship')
                          and (cast(:seniorities as text[]) is null or t.seniority = any(cast(:seniorities as text[])))
                          and (cast(:like as text) is null
                               or p.title ilike cast(:like as text) or p.company ilike cast(:like as text))
                        order by p.first_seen_at desc, p.id
                        limit :limit offset :offset
                        """)
                .param("roles", query.roles() == null ? null : query.roles().toArray(String[]::new))
                .param("location", query.locationPattern())
                .param("remote", query.remote())
                .param("fresher", query.fresherFriendly())
                .param("internship", query.internship())
                .param("seniorities", query.seniorities() == null ? null : query.seniorities().toArray(String[]::new))
                .param("like", like)
                .param("limit", limit)
                .param("offset", offset)
                .query((rs, row) -> new LivePosting(rs.getObject("id", UUID.class), rs.getString("company"),
                        rs.getString("title"), rs.getString("location_raw"), rs.getString("url"),
                        Sql.instant(rs, "first_seen_at"), rs.getString("role_category"), rs.getString("seniority"),
                        rs.getString("work_mode"), Sql.dbl(rs, "min_years"), Sql.dbl(rs, "max_years"),
                        rs.getString("domain"), Sql.list(rs, "skills")))
                .list();
    }

    /** When the last tick that checked boards successfully (fully or partly) finished. */
    public Optional<Instant> lastSuccessfulTick() {
        return Optional.ofNullable(jdbc.sql("select max(finished_at) as t from ticks where status in ('ok', 'partial')")
                .query((rs, row) -> Sql.instant(rs, "t")).single());
    }

    public boolean databaseUp() {
        return jdbc.sql("select 1").query(Integer.class).single() == 1;
    }
}
