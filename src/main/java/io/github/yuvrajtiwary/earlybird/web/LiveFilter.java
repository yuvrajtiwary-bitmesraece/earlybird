package io.github.yuvrajtiwary.earlybird.web;

import io.github.yuvrajtiwary.earlybird.persistence.PublicStatsRepository.LiveQuery;
import io.github.yuvrajtiwary.earlybird.poller.CatchUp;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.StringJoiner;

/**
 * The filters on /live (issue #94), read from its query string: {@code ?role=backend&where=india&level=fresher&q=java}.
 * Anything unknown counts as no filter, so a hand-edited URL can't reach the query with an unexpected value.
 * Public, with a public {@link #active()}, because the template reads it through SpEL.
 *
 * @param role  a role category's database value, or null for all
 * @param where {@code india} (located in India), {@code remote}, or null for anywhere
 * @param level {@code fresher} (fresher-friendly), {@code internship}, a seniority from {@link #SENIORITY}
 *              ({@code junior}, {@code mid}, {@code senior}, {@code staff}; issue #98), or null for any
 * @param q     words the title or company must contain, or null
 */
public record LiveFilter(String role, String where, String level, String q) {

    static final int MAX_QUERY = 60;
    /** In the order the filter lists them. */
    static final Map<String, String> PLACES = ordered("india", "India", "remote", "Remote");
    static final Map<String, String> LEVELS = ordered("fresher", "Fresher-friendly", "internship", "Internships",
            "junior", "Junior", "mid", "Mid-level", "senior", "Senior", "staff", "Staff and above");
    /** The tagger's seniority values behind each seniority level. */
    static final Map<String, List<String>> SENIORITY = Map.of("junior", List.of("new_grad", "junior"),
            "mid", List.of("mid"), "senior", List.of("senior"), "staff", List.of("staff_plus"));
    static final LiveFilter NONE = new LiveFilter(null, null, null, null);

    static LiveFilter of(String role, String where, String level, String q) {
        String place = where == null ? null : where.strip().toLowerCase(Locale.ROOT);
        String lvl = level == null ? null : level.strip().toLowerCase(Locale.ROOT);
        // Control characters become spaces (issue #193): Postgres text can't hold U+0000, so ?q=%00 was a 500.
        String text = q == null ? "" : q.replaceAll("\\p{Cntrl}", " ").strip().replaceAll("\\s+", " ");
        if (text.length() > MAX_QUERY) {
            text = text.substring(0, MAX_QUERY).strip();
        }
        return new LiveFilter(Format.role(role).orElse(null), PLACES.containsKey(place) ? place : null,
                LEVELS.containsKey(lvl) ? lvl : null, text.isEmpty() ? null : text);
    }

    /** /live's {@code page} parameter (issue #169): a whole number, or page 1 for anything else. */
    static int page(String raw) {
        if (raw == null || !raw.strip().matches("\\d{1,3}")) {
            return 1;
        }
        return Integer.parseInt(raw.strip());
    }

    private static Map<String, String> ordered(String... keysAndLabels) {
        Map<String, String> map = new LinkedHashMap<>();
        for (int i = 0; i < keysAndLabels.length; i += 2) {
            map.put(keysAndLabels[i], keysAndLabels[i + 1]);
        }
        return Collections.unmodifiableMap(map);
    }

    public boolean active() {
        return role != null || where != null || level != null || q != null;
    }

    /** /live's address with these filters on {@code page} (issue #169); page 1 needs no parameter. */
    public String href(int page) {
        StringJoiner query = new StringJoiner("&");
        add(query, "role", role);
        add(query, "where", where);
        add(query, "level", level);
        add(query, "q", q);
        if (page > 1) {
            query.add("page=" + page);
        }
        return query.length() == 0 ? "/live" : "/live?" + query;
    }

    private static void add(StringJoiner query, String name, String value) {
        if (value != null) {
            query.add(name + "=" + URLEncoder.encode(value, StandardCharsets.UTF_8));
        }
    }

    LiveQuery query() {
        return new LiveQuery(role == null ? null : List.of(role), "india".equals(where) ? CatchUp.INDIA_LOCATION : null,
                "remote".equals(where), "fresher".equals(level), "internship".equals(level),
                level == null ? null : SENIORITY.get(level), q);
    }
}
