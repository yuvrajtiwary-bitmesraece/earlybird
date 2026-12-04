package io.github.yuvrajtiwary.earlybird.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

import io.github.yuvrajtiwary.earlybird.common.Ids;
import io.github.yuvrajtiwary.earlybird.persistence.Board;
import io.github.yuvrajtiwary.earlybird.persistence.BoardRepository;
import io.github.yuvrajtiwary.earlybird.persistence.Posting;
import io.github.yuvrajtiwary.earlybird.persistence.PostingRepository;
import io.github.yuvrajtiwary.earlybird.persistence.PublicStatsRepository;
import io.github.yuvrajtiwary.earlybird.persistence.PublicStatsRepository.Count;
import io.github.yuvrajtiwary.earlybird.persistence.Source;
import io.github.yuvrajtiwary.earlybird.persistence.User;
import io.github.yuvrajtiwary.earlybird.persistence.UserRepository;
import io.github.yuvrajtiwary.earlybird.support.IntegrationTest;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import org.jsoup.Jsoup;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.info.BuildProperties;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Block 7 "done when": the pages render and the numbers match the database. The statistics are checked against
 * numbers worked out by hand, on data placed in a window of time no other test writes to.
 */
@IntegrationTest
class WebIT {


    @Autowired ObjectProvider<BuildProperties> buildProperties;
    @Autowired PublicStatsRepository stats;
    @Autowired PublicData data;
    @Autowired OutboundBudget outbound;
    @Autowired BoardRepository boards;
    @Autowired PostingRepository postings;
    @Autowired UserRepository users;
    @Autowired JdbcClient jdbc;
    @Value("${local.server.port}") int port;

    /** A posting first seen at {@code seen}; {@code published} may be null (as on Lever). */
    private UUID posting(Board board, String company, String title, Instant seen, Instant published) {
        return posting(board, company, title, "Bengaluru", seen, published);
    }

    private UUID posting(Board board, String company, String title, String location, Instant seen,
            Instant published) {
        Posting p = new Posting(Ids.newId(), board.id(), Source.GREENHOUSE, UUID.randomUUID().toString(),
                "https://jobs.example.com/" + UUID.randomUUID(), title, company, location, List.of(), published,
                seen, seen, 0, null, UUID.randomUUID().toString(), null, false, seen, false);
        assertThat(postings.insertIfAbsent(p)).isTrue();
        return p.id();
    }

    private void alert(User user, UUID posting, String mode, Instant created, Instant sent, String feedback) {
        jdbc.sql("""
                        insert into alerts (id, user_id, posting_id, score, matched_skills, missing_skills, mode, status,
                            created_at, sent_at, feedback, feedback_at)
                        values (:id, :u, :p, 80, '{}', '{}', :mode, :status, :created, :sent, :fb, :fbAt)
                        """)
                .param("id", Ids.newId()).param("u", user.id()).param("p", posting).param("mode", mode)
                .param("status", sent == null ? "queued" : "sent").param("created", utc(created))
                .param("sent", sent == null ? null : utc(sent)).param("fb", feedback)
                .param("fbAt", feedback == null ? null : utc(sent)).update();
    }

    private static OffsetDateTime utc(Instant i) {
        return OffsetDateTime.ofInstant(i, ZoneOffset.UTC);
    }

    private Board newBoard() {
        String token = "web-" + UUID.randomUUID().toString().substring(0, 8);
        boards.insertIfAbsent(Source.GREENHOUSE, token, "Web " + token);
        return boards.find(Source.GREENHOUSE, token).orElseThrow();
    }

    private User newUser() {
        // A random id far from the ranges other tests count up from, since they share this database.
        long tg = java.util.concurrent.ThreadLocalRandom.current().nextLong(5_000_000_000L, 6_000_000_000L);
        return users.create(tg, tg, "Web", null, Instant.now());
    }

    @Test
    void theStatisticsMatchHandWorkedNumbers() {
        // A day 40 days ago: nothing else in the test database is there.
        Instant t0 = Instant.parse("2026-10-18T06:00:00Z");
        Instant from = t0.minus(Duration.ofHours(1));
        Instant until = t0.plus(Duration.ofHours(6));
        Board board = newBoard();
        User user = newUser();

        // Four timely instant alerts, 10/20/30/40 s after their postings were found.
        // percentile_cont: p50 = 25 s; p95 = 30 + 0.85 × 10 = 38.5 s.
        int[] lags = {10, 20, 30, 40};
        for (int i = 0; i < lags.length; i++) {
            Instant seen = t0.plusSeconds(60L * i);
            // The first two come from Greenhouse with a publish time 100 s before we found them: 110 s and 120 s.
            Instant published = i < 2 ? seen.minusSeconds(100) : null;
            UUID p = posting(board, i % 2 == 0 ? "Acme" : "Beta", "Engineer " + i, seen, published);
            alert(user, p, "instant", seen.plusSeconds(1), seen.plusSeconds(lags[i]), i == 3 ? "not_relevant" : "relevant");
        }
        // Not counted for latency: a "recent match" sent 2 h after the posting was found, and a digest alert.
        UUID old = posting(board, "Acme", "Old job", t0, null);
        alert(user, old, "instant", t0.plus(Duration.ofHours(2)), t0.plus(Duration.ofHours(2)).plusSeconds(5), null);
        UUID digest = posting(board, "Gamma", "Digest job", t0, null);
        alert(user, digest, "digest", t0.plusSeconds(1), t0.plus(Duration.ofHours(3)), null);

        var delivery = stats.deliveryLag(from, until);
        assertThat(delivery.count()).isEqualTo(4);
        assertThat(delivery.p50()).isCloseTo(25.0, within(0.001));
        assertThat(delivery.p95()).isCloseTo(38.5, within(0.001));

        var published = stats.publishedToAlert(from, until);
        assertThat(published.count()).isEqualTo(2);
        assertThat(published.p50()).isCloseTo(115.0, within(0.001));
        assertThat(published.p95()).isCloseTo(119.5, within(0.001));

        var relevance = stats.relevance(from, until);
        assertThat(relevance.relevant()).isEqualTo(3);
        assertThat(relevance.notRelevant()).isEqualTo(1);

        assertThat(stats.topCompanies(from, until, 10)).containsExactly(
                new Count("Acme", 3), new Count("Beta", 2), new Count("Gamma", 1));
        assertThat(stats.postingsPerDay(from)).containsEntry(LocalDate.of(2026, 10, 18), 6);
        assertThat(stats.alertsPerDay(from)).containsEntry(LocalDate.of(2026, 10, 18), 6);

        // An empty window has no percentiles, not zeros.
        var none = stats.deliveryLag(from.minus(Duration.ofDays(1)), from);
        assertThat(none.count()).isZero();
        assertThat(none.p50()).isNull();
    }

    @Test
    void pagesRenderAndEscapePostingText() throws Exception {
        Board board = newBoard();
        String title = "<script>alert(1)</script> Backend Engineer " + UUID.randomUUID().toString().substring(0, 6);
        UUID id = posting(board, "Evil & Co", title, Instant.now(), null);
        jdbc.sql("""
                        insert into posting_tags (posting_id, role_category, seniority, fresher_friendly, employment_type,
                            work_mode, remote_scope, cities, countries, skills, tagger, enriched_at)
                        values (:p, 'backend', 'junior', true, 'full_time', 'hybrid', 'unknown', '{}', '{IN}',
                            '{Java}', 'fallback', now())
                        """).param("p", id).update();
        data.clear();

        HttpResponse<String> live = get("/live?role=backend");
        assertThat(live.statusCode()).isEqualTo(200);
        assertThat(live.body()).contains("&lt;script&gt;alert(1)&lt;/script&gt; Backend Engineer", "Evil &amp; Co",
                "Junior · Hybrid", "found just now", "src=\"/live.js");
        assertThat(live.body()).doesNotContain("<script>");
        assertThat(get("/live?role=frontend").body()).doesNotContain("Evil &amp; Co");

        for (String page : List.of("/", "/stats", "/status", "/privacy")) {
            HttpResponse<String> response = get(page);
            assertThat(response.statusCode()).as(page).isEqualTo(200);
            assertThat(response.body().length()).as(page + " stays under 100 KB").isLessThan(100_000);
            assertThat(response.headers().firstValue("Content-Security-Policy")).hasValueSatisfying(
                    csp -> assertThat(csp).contains("default-src 'self'", "frame-ancestors 'none'"));
            assertThat(response.headers().firstValue("X-Content-Type-Options")).hasValue("nosniff");
            assertThat(response.headers().firstValue("Referrer-Policy")).hasValue("strict-origin-when-cross-origin");
        }
        // The home page lists the newest postings too, so their text must be escaped there as well.
        assertThat(get("/").body()).contains("open tech roles in the live feed", "https://t.me/EarlyBirdTestBot",
                "https://ai-mock-interview-dev2.vercel.app/").doesNotContain("<script>");
        assertThat(get("/stats").body()).contains("<svg").containsPattern("(<rect[^>]*class=\"bar[^\"]*\"[^>]*>[\\s\\S]*?){28}");
        HttpResponse<String> status = get("/status");
        assertThat(status.body()).contains("Database", "OK", "not used (in-process event bus)")
                .doesNotContain(WebController.GITHUB + "/commit/");
        BuildProperties build = buildProperties.getIfAvailable();
        if (build != null) {
            assertThat(status.body()).contains("Version", build.getVersion());
        }
    }

    /** Issues #87 and #93: the home page lists the newest tech jobs, in India or abroad, not every new posting. */
    @Test
    void theHomePageListsTheNewestTechJobs() throws Exception {
        Board board = newBoard();
        String tag = UUID.randomUUID().toString().substring(0, 8);
        Instant now = Instant.now();
        UUID india = posting(board, "Home " + tag, "Platform Engineer " + tag, "Pune, Maharashtra, IN", now, null);
        UUID london = posting(board, "Home " + tag, "London Engineer " + tag, "London, GB", now, null);
        UUID sales = posting(board, "Home " + tag, "Account Executive " + tag, "Mumbai, IN", now, null);
        tag(india, "backend");
        tag(london, "backend");
        tag(sales, "other");

        var newest = stats.latest(new PublicStatsRepository.LiveQuery(Format.ROLES.keySet(), null, false, false, false,
                null, null), 50);
        assertThat(newest).extracting(PublicStatsRepository.LivePosting::id).contains(india, london)
                .doesNotContain(sales);
        data.clear();
        String home = get("/").body();
        assertThat(home).contains("Platform Engineer " + tag, "London Engineer " + tag)
                .doesNotContain("Account Executive " + tag);
        // Issue #98: each job has a Practice link to a Fledgling interview for it, with its title and skills.
        assertThat(home).contains("dashboard/new?type=technical&amp;role=Platform+Engineer+" + tag
                + "&amp;company=Home+" + tag + "&amp;skills=Java");
        // The top bar is plain links; the call to action lives in the hero.
        assertThat(Jsoup.parse(home).select("header .button")).isEmpty();
    }

    /** Issue #94: /live filters by role, place, level and words, and anything unknown is ignored. */
    @Test
    void theLiveFeedFiltersByRolePlaceLevelAndWords() throws Exception {
        Board board = newBoard();
        String tag = UUID.randomUUID().toString().substring(0, 8);
        Instant now = Instant.now();
        UUID pune = posting(board, "Filter " + tag, "Pune Engineer " + tag, "Pune, IN", now, null);
        UUID london = posting(board, "Filter " + tag, "London Engineer " + tag, "London, GB", now, null);
        tag(pune, "backend");
        tag(london, "backend");
        data.clear();

        assertThat(get("/live?role=backend&where=india&q=" + tag).body()).contains("Pune Engineer " + tag)
                .doesNotContain("London Engineer " + tag);
        assertThat(get("/live?q=London+Engineer+" + tag).body()).contains("London Engineer " + tag)
                .doesNotContain("Pune Engineer " + tag);
        assertThat(get("/live?role=frontend&q=" + tag).body()).doesNotContain("Engineer " + tag)
                .contains("No open jobs match these filters");
        // Unknown values are no filter, and a search with LIKE's wildcards matches them literally.
        assertThat(get("/live?where=mars&level=ceo&q=" + tag).body())
                .contains("Pune Engineer " + tag, "London Engineer " + tag);
        assertThat(get("/live?q=%25%25%25" + tag).body()).doesNotContain("Engineer " + tag);
        // Issue #98: levels by seniority too. Both postings are tagged junior.
        assertThat(get("/live?level=junior&q=" + tag).body()).contains("Pune Engineer " + tag, "London Engineer " + tag);
        assertThat(get("/live?level=senior&q=" + tag).body()).doesNotContain("Engineer " + tag);
    }

    /**
     * Issue #169: /live shows 100 jobs a page, with links to older and newer pages that keep the filters, and only the
     * first page refreshes itself.
     */
    @Test
    void theLiveFeedPagesThroughOlderJobs() throws Exception {
        Board board = newBoard();
        String tag = UUID.randomUUID().toString().substring(0, 8);
        Instant now = Instant.now();
        for (int i = 0; i < 105; i++) {
            posting(board, "Pages " + tag, String.format("Job %03d %s", i, tag), now.minusSeconds(i), null);
        }
        data.clear();

        String first = get("/live?q=" + tag).body();
        assertThat(first).contains("Job 000 " + tag, "Job 099 " + tag, "Older jobs", "/live?q=" + tag + "&amp;page=2",
                "data-refresh=\"true\"").doesNotContain("Job 100 " + tag, "Newer jobs");

        String second = get("/live?q=" + tag + "&page=2").body();
        assertThat(second).contains("Job 100 " + tag, "Job 104 " + tag, "Newer jobs", "Page 2", "data-refresh=\"false\"")
                .doesNotContain("Job 099 " + tag, "Older jobs");
        assertThat(Jsoup.parse(second).select(".pager a").attr("href")).isEqualTo("/live?q=" + tag);

        // Anything but a page number is page 1; past the last page is the last page.
        assertThat(get("/live?q=" + tag + "&page=abc").body()).contains("Job 000 " + tag);
        assertThat(get("/live?q=" + tag + "&page=99").body()).contains("Page 10").doesNotContain("Job 000 " + tag);
    }

    private void tag(UUID posting, String role) {
        jdbc.sql("""
                        insert into posting_tags (posting_id, role_category, seniority, fresher_friendly,
                            employment_type, work_mode, remote_scope, cities, countries, skills, tagger, enriched_at)
                        values (:p, :role, 'junior', true, 'full_time', 'hybrid', 'unknown', '{}', '{IN}', '{Java}',
                            'fallback', now())
                        """).param("p", posting).param("role", role).update();
    }

    @Test
    void pagesHaveKeyboardAccessibleNavigation() throws Exception {
        for (String page : List.of("/", "/live", "/stats", "/status", "/privacy")) {
            HttpResponse<String> response = get(page);
            assertThat(response.statusCode()).as(page).isEqualTo(200);
            var document = Jsoup.parse(response.body());
            var skipLink = document.selectFirst("a[href]");
            assertThat(skipLink).as("%s has a skip link as its first link", page).isNotNull();
            assertThat(skipLink.attr("href")).isEqualTo("#content");
            assertThat(skipLink.text()).isEqualTo("Skip to content");
            assertThat(document.select("main#content[tabindex=-1]")).hasSize(1);
            assertThat(document.select("header nav[aria-label]")).hasSize(1);
            assertThat(document.select("header .brand [aria-hidden=true]")).hasSize(1);
            assertThat(document.select("header a[aria-current=page]").eachAttr("href")).containsExactly(page);
        }
    }

    @Test
    void thePublicApiIsJsonAndOpenToOtherSites() throws Exception {
        data.clear();
        HttpResponse<String> stats = get("/api/public/stats");
        assertThat(stats.statusCode()).isEqualTo(200);
        assertThat(stats.headers().firstValue("Content-Type")).hasValueSatisfying(t -> assertThat(t).startsWith("application/json"));
        assertThat(stats.body()).contains("\"boardsChecked\"", "\"postingsPerDay\"", "\"deliveryP95\"");

        HttpResponse<String> cors = get("/api/public/postings", "Origin", "https://someone-else.example");
        assertThat(cors.statusCode()).isEqualTo(200);
        assertThat(cors.headers().firstValue("Access-Control-Allow-Origin")).hasValue("*");
        assertThat(cors.body()).startsWith("[");
    }

    /** Issue #56: card and logo URLs carry ?v=, so they're cached for a year; the stylesheet for a day. */
    @Test
    void versionedImagesAreCachedForAYear() throws Exception {
        HttpResponse<String> card = get("/cards/welcome.png?v=2");
        assertThat(card.statusCode()).isEqualTo(200);
        assertThat(card.headers().firstValue("Cache-Control")).get().asString()
                .contains("max-age=31536000", "public", "immutable");
        assertThat(get("/style.css").headers().firstValue("Cache-Control")).get().asString()
                .contains("max-age=86400").doesNotContain("immutable");
        // Issue #98: the home page's own pictures too.
        HttpResponse<String> picture = get("/img/stripe-card.png?v=1");
        assertThat(picture.statusCode()).isEqualTo(200);
        assertThat(picture.headers().firstValue("Cache-Control")).get().asString()
                .contains("max-age=31536000", "immutable");
    }

    /** Issue #143: Tomcat counts what each response really sent into the web layer's daily byte budget. */
    @Test
    void theBytesEachResponseSendsAreCounted() throws Exception {
        long before = outbound.sentToday();
        int size = get("/privacy").body().length();

        long counted = 0;
        for (int i = 0; i < 50 && counted < size / 2; i++) { // counted just after the response finishes
            counted = outbound.sentToday() - before;
            Thread.sleep(20);
        }
        assertThat(counted).as("at least the page, compressed or not").isGreaterThanOrEqualTo(size / 10);
    }

    /**
     * Issue #60: the site has its own icons. Without one, /favicon.ico was a 404, and the Netlify proxy filled the
     * tab with Netlify's logo instead.
     */
    @Test
    void theSiteHasItsOwnIcons() throws Exception {
        for (String icon : List.of("/favicon.ico", "/apple-touch-icon.png")) {
            HttpResponse<String> response = get(icon);
            assertThat(response.statusCode()).as(icon).isEqualTo(200);
            assertThat(response.headers().firstValue("Content-Type")).as(icon).get().asString().startsWith("image/");
            assertThat(response.headers().firstValue("Cache-Control")).as(icon).get().asString()
                    .contains("max-age=604800", "public");
        }
        assertThat(get("/").body()).contains("<link rel=\"icon\" href=\"/favicon.ico\"",
                "<link rel=\"apple-touch-icon\" href=\"/apple-touch-icon.png\">");
    }

    /** Issue #193: a missing page gets the site's own page, not Spring's "Whitelabel Error Page". */
    @Test
    void aMissingPageGetsTheSitesOwnErrorPage() throws Exception {
        HttpResponse<String> missing = get("/no-such-page", "Accept", "text/html");
        assertThat(missing.statusCode()).isEqualTo(404);
        assertThat(missing.body()).contains("There is no page here", "href=\"/live\"", "Page not found · EarlyBird")
                .doesNotContain("Whitelabel");
        // A NUL in the search reached Postgres, which refused it: a server error.
        assertThat(get("/live?q=%00java", "Accept", "text/html").statusCode()).isEqualTo(200);
    }

    @Test
    void robotsExcludesOnlyNonPageEndpoints() throws Exception {
        HttpResponse<String> response = get("/robots.txt");
        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.headers().firstValue("Content-Type")).hasValueSatisfying(
                value -> assertThat(value.split(";", 2)[0]).isEqualTo("text/plain"));
        assertThat(response.body().lines().toList()).containsExactly(
                "User-agent: *", "Disallow: /api/", "Disallow: /actuator/", "Disallow: /internal/", "Disallow: /telegram/");
    }

    @Test
    void sharedPagesDescribeTheirOwnTitleAndUrl() throws Exception {
        for (String path : List.of("/", "/privacy")) {
            var response = get(path);
            assertThat(response.statusCode()).isEqualTo(200);
            var page = org.jsoup.Jsoup.parse(response.body());
            String title = path.equals("/") ? "Job alerts on Telegram · EarlyBird" : "Privacy · EarlyBird";
            assertThat(page.select("meta[property=og:title]").attr("content")).isEqualTo(title);
            assertThat(page.select("meta[property=og:url]").attr("content")).isEqualTo("https://earlybird.test" + path);
            assertThat(page.select("meta[property=og:image]").attr("content"))
                    .startsWith("https://earlybird.test/cards/welcome.png?v=");
            assertThat(page.select("meta[property=og:description]").attr("content"))
                    .isNotBlank().isEqualTo(page.select("meta[name=description]").attr("content"));
            assertThat(page.select("meta[name=twitter:card]").attr("content")).isEqualTo("summary_large_image");
        }
    }

    private HttpResponse<String> get(String path, String... headers) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path)).GET();
        for (int i = 0; i < headers.length; i += 2) {
            request.header(headers[i], headers[i + 1]);
        }
        try (HttpClient http = HttpClient.newHttpClient()) {
            return http.send(request.build(), HttpResponse.BodyHandlers.ofString());
        }
    }
}
