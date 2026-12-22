package io.github.yuvrajtiwary.earlybird.poller;

import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.absent;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.equalToJson;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.matchingJsonPath;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.github.tomakehurst.wiremock.WireMockServer;
import io.github.yuvrajtiwary.earlybird.events.EventBus;
import io.github.yuvrajtiwary.earlybird.events.EventEnvelope;
import io.github.yuvrajtiwary.earlybird.events.PostingClosed;
import io.github.yuvrajtiwary.earlybird.events.PostingDiscovered;
import io.github.yuvrajtiwary.earlybird.events.Topic;
import io.github.yuvrajtiwary.earlybird.persistence.Board;
import io.github.yuvrajtiwary.earlybird.persistence.BoardRepository;
import io.github.yuvrajtiwary.earlybird.persistence.Posting;
import io.github.yuvrajtiwary.earlybird.persistence.PostingRepository;
import io.github.yuvrajtiwary.earlybird.persistence.Source;
import io.github.yuvrajtiwary.earlybird.persistence.TickRepository;
import io.github.yuvrajtiwary.earlybird.poller.BoardCheckResult.Outcome;
import io.github.yuvrajtiwary.earlybird.support.IntegrationTest;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.LongStream;
import java.util.stream.IntStream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import tools.jackson.databind.json.JsonMapper;

/**
 * The poller against real Postgres and a fake Greenhouse board (WireMock), through every rule: baseline,
 * new jobs, 304s, closing and reopening, the empty-board guard, reposts, errors and a full tick.
 */
@IntegrationTest
class PollerIT {

    private static final List<EventEnvelope<?>> EVENTS = new CopyOnWriteArrayList<>();
    private static final AtomicBoolean SUBSCRIBED = new AtomicBoolean();
    private static final JsonMapper JSON = JsonMapper.builder().build();

    @Autowired BoardChecker checker;
    @Autowired TickService ticks;
    @Autowired BoardRepository boards;
    @Autowired PostingRepository postings;
    @Autowired TickRepository tickRepository;
    @Autowired EventBus bus;
    @Autowired WireMockServer fakeBoards;

    record Job(String id, String title, Instant firstPublished, String text) {}

    @BeforeEach
    void listenToEvents() {
        if (SUBSCRIBED.compareAndSet(false, true)) {
            bus.subscribe(Topic.JOBS_DISCOVERED, "poller-it-discovered", PostingDiscovered.class, EVENTS::add);
            bus.subscribe(Topic.JOBS_CLOSED, "poller-it-closed", PostingClosed.class, EVENTS::add);
        }
    }

    // ---------------------------------------------------------------------------------------------- tests

    @Test
    void theFirstCheckStoresABaselineAndOnlyAnnouncesRecentJobs() {
        Board board = newBoard();
        stubBaseline(board, job("1", Duration.ofHours(2)), job("2", Duration.ofDays(10)), job("3", Duration.ofDays(30)));

        BoardCheckResult result = checker.check(board);

        assertThat(result.outcome()).isEqualTo(Outcome.UPDATED);
        assertThat(result.newPostings()).isEqualTo(3);
        Map<String, Posting> stored = stored(board);
        assertThat(stored.values()).allMatch(Posting::baseline);
        // Published 2 h ago: kept for tagging and announced (as baseline).
        assertThat(stored.get("1").descriptionText()).contains("Build service 1");
        assertThat(stored.get("1").eventPublishedAt()).isNotNull();
        // Older: stored only, to detect closures later. No description kept, nothing announced.
        assertThat(stored.get("2").descriptionText()).isNull();
        assertThat(stored.get("2").eventPublishedAt()).isNull();
        assertThat(stored.get("3").eventPublishedAt()).isNull();

        await().untilAsserted(() -> assertThat(discovered(board)).extracting(PostingDiscovered::externalId)
                .containsExactly("1"));
        assertThat(discovered(board).getFirst().baseline()).isTrue();
        Board after = reload(board);
        assertThat(after.lastSuccessAt()).isNotNull();
        assertThat(after.lastJobCount()).isEqualTo(3);
    }

    @Test
    void laterChecksAnnounceNewJobsSkipUnchangedBoardsAndCloseMissingJobs() {
        Board board = newBoard();
        Job one = job("1", Duration.ofDays(30));
        Job two = job("2", Duration.ofDays(30));
        Job three = job("3", Duration.ofMinutes(5));
        stubBaseline(board, one, two);
        checker.check(board);

        // A new job appears: fetched in detail, stored as non-baseline, announced.
        stubList(board, "W/\"v2\"", one, two, three);
        stubDetail(board, three);
        assertThat(checker.check(reload(board)).newPostings()).isEqualTo(1);
        Posting fresh = stored(board).get("3");
        assertThat(fresh.baseline()).isFalse();
        assertThat(fresh.descriptionText()).contains("Build service 3");
        assertThat(fresh.eventPublishedAt()).isNotNull();
        await().untilAsserted(() -> assertThat(discovered(board)).extracting(PostingDiscovered::externalId)
                .containsExactly("3"));
        assertThat(reload(board).etag()).isEqualTo("W/\"v2\"");

        // Nothing changed: the ETag gets a 304 and nothing is parsed.
        stubNotModified(board, "W/\"v2\"");
        assertThat(checker.check(reload(board)).outcome()).isEqualTo(Outcome.NOT_MODIFIED);

        // Job 1 disappears: one miss is tolerated, the second closes it.
        stubList(board, "W/\"v3\"", two, three);
        assertThat(checker.check(reload(board)).closedPostings()).isZero();
        assertThat(stored(board).get("1").missingCount()).isEqualTo(1);
        assertThat(stored(board).get("1").closedAt()).isNull();

        // The board doesn't change again, so a real server answers 304 from now on. That is the second miss
        // (issue #201): it used to wait for the board's next real change.
        stubNotModified(board, "W/\"v3\"");
        BoardCheckResult unchanged = checker.check(reload(board));
        assertThat(unchanged.outcome()).isEqualTo(Outcome.NOT_MODIFIED);
        assertThat(unchanged.closedPostings()).isEqualTo(1);
        Posting closed = stored(board).get("1");
        assertThat(closed.closedAt()).isNotNull();
        await().untilAsserted(() -> assertThat(closedEvents())
                .extracting(PostingClosed::postingId).contains(closed.id()));

        // It comes back (boards occasionally drop a job briefly): reopened, not re-announced.
        stubList(board, "W/\"v4\"", one, two, three);
        assertThat(checker.check(reload(board)).newPostings()).isZero();
        assertThat(stored(board).get("1").closedAt()).isNull();
        assertThat(stored(board).get("1").missingCount()).isZero();
    }

    /**
     * Issue #222: a full list identical to the last one only moves the board's times on, until a job it leaves out
     * still has a miss to count. Its ETag changing (the text of a job, say) doesn't make it new.
     */
    @Test
    void anUnchangedListOnlyMovesTheBoardOnButMissesAreStillCounted() {
        Board board = newBoard();
        Job one = job("1", Duration.ofDays(30));
        Job two = job("2", Duration.ofDays(30));
        stubBaseline(board, one, two);
        checker.check(board);

        stubList(board, "W/\"u2\"", two, one);
        BoardCheckResult same = checker.check(reload(board));
        assertThat(same.outcome()).isEqualTo(Outcome.UNCHANGED);
        assertThat(same.newPostings()).isZero();
        Board after = reload(board);
        assertThat(after.etag()).isEqualTo("W/\"u2\"");
        assertThat(after.lastJobCount()).isEqualTo(2);
        assertThat(after.lastSuccessAt()).isEqualTo(after.lastCheckedAt()).isAfter(board.lastCheckedAt() == null
                ? Instant.EPOCH : board.lastCheckedAt());
        assertThat(stored(board).values()).allMatch(p -> p.missingCount() == 0 && p.closedAt() == null);

        // Job 1 goes: one miss. The same list again must count the second miss, not skip it.
        stubList(board, "W/\"u3\"", two);
        assertThat(checker.check(reload(board)).outcome()).isEqualTo(Outcome.UPDATED);
        assertThat(stored(board).get("1").missingCount()).isEqualTo(1);
        stubList(board, "W/\"u4\"", two);
        BoardCheckResult second = checker.check(reload(board));
        assertThat(second.outcome()).isEqualTo(Outcome.UPDATED);
        assertThat(second.closedPostings()).isEqualTo(1);
        assertThat(stored(board).get("1").closedAt()).isNotNull();

        // Now nothing is left counting misses, so the same list again is unchanged.
        stubList(board, "W/\"u5\"", two);
        assertThat(checker.check(reload(board)).outcome()).isEqualTo(Outcome.UNCHANGED);
    }

    @Test
    void aBoardThatSuddenlyListsNothingIsIgnoredTwiceThenBelieved() {
        Board board = newBoard();
        stubBaseline(board, job("1", Duration.ofDays(9)), job("2", Duration.ofDays(9)), job("3", Duration.ofDays(9)),
                job("4", Duration.ofDays(9)), job("5", Duration.ofDays(9)));
        checker.check(board);
        stubList(board, "W/\"empty\"");

        for (int attempt = 1; attempt <= 2; attempt++) {
            assertThat(checker.check(reload(board)).outcome()).isEqualTo(Outcome.SUSPICIOUS_EMPTY);
            assertThat(stored(board).values()).allMatch(p -> p.missingCount() == 0 && p.closedAt() == null);
            assertThat(reload(board).consecutiveEmptyChecks()).isEqualTo(attempt);
            assertThat(reload(board).consecutiveFailures()).isEqualTo(attempt);
        }

        BoardCheckResult believed = checker.check(reload(board));
        assertThat(believed.outcome()).isEqualTo(Outcome.UPDATED);
        assertThat(stored(board).values()).allMatch(p -> p.missingCount() == 1 && p.closedAt() == null);
        assertThat(reload(board).consecutiveFailures()).isZero();

        // The empty list's ETag is stored, so every later check is a 304; that must still close the jobs (#201).
        stubNotModified(board, "W/\"empty\"");
        assertThat(checker.check(reload(board)).closedPostings()).isEqualTo(5);
    }

    @Test
    void aRepostIsStoredButNotAnnounced() {
        Board board = newBoard();
        Job original = new Job("1", "Backend Engineer", Instant.now().minus(Duration.ofDays(20)), "Build payments APIs");
        stubBaseline(board, original);
        checker.check(board);

        // Same title, place and text under a new id: the company bumped the job to the top.
        Job bumped = new Job("2", original.title(), Instant.now(), original.text());
        stubList(board, "W/\"r2\"", original, bumped);
        stubDetail(board, bumped);
        assertThat(checker.check(reload(board)).newPostings()).isEqualTo(1);

        Posting repost = stored(board).get("2");
        assertThat(repost.repost()).isTrue();
        assertThat(repost.contentHash()).isEqualTo(stored(board).get("1").contentHash());
        assertThat(repost.eventPublishedAt()).isNull();
        assertThat(repost.descriptionText()).isNull();
    }

    @Test
    void aBoardErrorIsRecordedAndTheNextCheckIsStillTheBaseline() {
        Board board = newBoard(); // nothing stubbed: WireMock answers 404

        BoardCheckResult result = checker.check(board);

        assertThat(result.outcome()).isEqualTo(Outcome.FAILED);
        Board after = reload(board);
        assertThat(after.consecutiveFailures()).isEqualTo(1);
        assertThat(after.lastError()).contains("404");
        assertThat(after.lastSuccessAt()).isNull();
        assertThat(stored(board)).isEmpty();
    }

    @Test
    void aTickChecksTheBoardsThatAreDueAndRecordsItself() {
        Board board = newBoard();
        stubBaseline(board, job("1", Duration.ofHours(1)));
        int due = boards.findDue(java.time.Instant.now()).size();

        TickService.TickSummary summary = ticks.runTick();

        int expected = Math.min(due, TickService.MAX_BOARDS_PER_TICK);
        assertThat(summary.boardsChecked()).isEqualTo(expected);
        assertThat(reload(board).lastSuccessAt()).isNotNull();
        TickRepository.Tick tick = tickRepository.findById(summary.tickId()).orElseThrow();
        assertThat(tick.finishedAt()).isNotNull();
        assertThat(tick.boardsChecked()).isEqualTo(expected);
        assertThat(tick.status()).isNotEqualTo(TickRepository.Status.RUNNING);

        // Just checked, so not due again until its next slot: an immediate second tick leaves it alone.
        java.time.Instant checkedAt = reload(board).lastCheckedAt();
        ticks.runTick();
        assertThat(reload(board).lastCheckedAt()).isEqualTo(checkedAt);
        assertThat(boards.findDue(java.time.Instant.now())).extracting(Board::id).doesNotContain(board.id());
    }

    /**
     * Issue #110: a Workday board's regular check reads only its newest page, so a job missing from it stays open.
     * The day's full list, which pages to the end, is what closes jobs.
     */
    @Test
    void aWorkdayBoardsNewestPageClosesNothingButItsFullListDoes() {
        String tenant = "acme" + UUID.randomUUID().toString().replace("-", "").substring(0, 8);
        String token = tenant + ".wd1.Careers";
        boards.insertIfAbsent(Source.WORKDAY, token, "Acme " + tenant);
        Board board = boards.find(Source.WORKDAY, token).orElseThrow();
        String api = "/workday/" + tenant + ".wd1/wday/cxs/" + tenant + "/Careers";
        fakeBoards.stubFor(post(urlPathEqualTo(api + "/jobs"))
                .withRequestBody(matchingJsonPath("$.appliedFacets", equalToJson("{}")))
                .willReturn(okJson("""
                        {"total": 21, "jobPostings": [], "facets": [{"facetParameter": "locationCountry",
                          "values": [{"descriptor": "India", "id": "in", "count": 21}]}]}""")));
        // R1 is new today; the rest are 10 days old.
        List<String[]> old = IntStream.rangeClosed(1, 21)
                .mapToObj(i -> new String[] {"R" + i, i == 1 ? "Posted Today" : "Posted 10 Days Ago"}).toList();
        stubWorkdayPage(api, 0, 21, old.subList(0, 20));
        stubWorkdayPage(api, 20, 0, old.subList(20, 21));
        fakeBoards.stubFor(get(urlPathEqualTo(api + "/job/India-Bengaluru/Engineer-R1_R1")).willReturn(okJson("""
                {"jobPostingInfo": {"title": "Engineer R1", "location": "India, Pune", "timeType": "Full time",
                  "jobDescription": "<p>Ship Kotlin services.</p>"}}""")));

        // The first check lists all of India: the baseline. Issue #112: R1, which it announces, is described.
        assertThat(checker.check(board).newPostings()).isEqualTo(21);
        assertThat(reload(board).etag()).startsWith("full:");
        Posting announced = stored(board).get("R1");
        assertThat(announced.baseline()).isTrue();
        assertThat(announced.descriptionText()).contains("Ship Kotlin services.");
        assertThat(announced.locationRaw()).isEqualTo("India, Pune");
        assertThat(announced.eventPublishedAt()).isNotNull();
        assertThat(stored(board).get("R2").descriptionText()).isNull();

        // Later that day the newest page starts with a new job, and R1 has dropped off it. Only that page is read.
        List<String[]> newest = new ArrayList<>();
        newest.add(new String[] {"R22", "Posted Today"});
        newest.addAll(old.subList(1, 20));
        stubWorkdayPage(api, 0, 22, newest);
        fakeBoards.stubFor(get(urlPathEqualTo(api + "/job/India-Bengaluru/Engineer-R22_R22")).willReturn(okJson("""
                {"jobPostingInfo": {"title": "Engineer R22", "location": "India, Bengaluru", "timeType": "Full time",
                  "jobDescription": "<p>Build services in Java and PostgreSQL.</p>"}}""")));
        assertThat(checker.check(reload(board)).newPostings()).isEqualTo(1);
        assertThat(checker.check(reload(board)).closedPostings()).isZero();
        Posting fresh = stored(board).get("R22");
        assertThat(fresh.baseline()).isFalse();
        assertThat(fresh.descriptionText()).contains("Time type: Full time.", "Build services in Java");
        assertThat(stored(board).get("R1").missingCount()).isZero();
        assertThat(stored(board).get("R1").closedAt()).isNull();

        // Two new days' full lists, to the end, without R1: it closes. R21, on the second page, stays open.
        for (int day = 0; day < 2; day++) {
            boards.recordSuccess(board.id(), Instant.now(), 22, "full:2000-01-0" + (day + 1));
            checker.check(reload(board));
        }
        assertThat(stored(board).get("R1").closedAt()).isNotNull();
        assertThat(stored(board).get("R21").closedAt()).isNull();
    }

    /**
     * Issue #118: an Eightfold site (Microsoft's) works like Workday. A session comes first (robots.txt sets the cookie
     * its API wants), a later check reads only the newest page and closes nothing, and the day's full list closes jobs.
     */
    @Test
    void anEightfoldSiteStartsASessionAndOnlyItsFullListClosesJobs() {
        String host = "careers.acme" + UUID.randomUUID().toString().replace("-", "").substring(0, 8) + ".com";
        boards.insertIfAbsent(Source.EIGHTFOLD, host, "Acme " + host);
        Board board = boards.find(Source.EIGHTFOLD, host).orElseThrow();
        String site = "/eightfold/" + host;
        fakeBoards.stubFor(get(urlPathEqualTo(site + "/robots.txt"))
                .willReturn(aResponse().withBody("User-agent: *\n")
                        .withHeader("Set-Cookie", "_vs=" + host + "; Path=/")));
        long now = Instant.now().getEpochSecond();
        long tenDaysAgo = now - 10 * 86_400;
        // 1001 is new today; the rest are 10 days old. Ten jobs a page.
        List<long[]> jobs = LongStream.rangeClosed(1001, 1011)
                .mapToObj(id -> new long[] {id, id == 1001 ? now : tenDaysAgo}).toList();
        stubEightfoldPage(site, host, 0, 11, jobs.subList(0, 10));
        stubEightfoldPage(site, host, 10, 11, jobs.subList(10, 11));
        stubEightfoldJob(site, 1001, "India, Maharashtra, Pune", "<p>Ship Kotlin services.</p>");

        // The first check lists all of India: the baseline. 1001, posted today, is announced and described.
        assertThat(checker.check(board).newPostings()).isEqualTo(11);
        assertThat(reload(board).etag()).startsWith("full:");
        Posting announced = stored(board).get("1001");
        assertThat(announced.baseline()).isTrue();
        assertThat(announced.descriptionText()).contains("Employment type: Full-Time.", "Ship Kotlin services.");
        assertThat(announced.locationRaw()).isEqualTo("India, Maharashtra, Pune");
        assertThat(stored(board).get("1002").descriptionText()).isNull();

        // Later that day the newest page starts with a new job, and 1001 has dropped off it. Only that page is read.
        List<long[]> newest = new ArrayList<>();
        newest.add(new long[] {1012, now});
        newest.addAll(jobs.subList(1, 10));
        stubEightfoldPage(site, host, 0, 11, newest);
        stubEightfoldJob(site, 1012, "India, Karnataka, Bangalore", "<p>Build services in Java and PostgreSQL.</p>");
        assertThat(checker.check(reload(board)).newPostings()).isEqualTo(1);
        assertThat(checker.check(reload(board)).closedPostings()).isZero();
        Posting fresh = stored(board).get("1012");
        assertThat(fresh.baseline()).isFalse();
        assertThat(fresh.descriptionText()).contains("Build services in Java");
        assertThat(stored(board).get("1001").closedAt()).isNull();
        fakeBoards.verify(1, getRequestedFor(urlPathEqualTo(site + "/robots.txt")));

        // Two new days' full lists, to the end, without 1001: it closes. 1011, on the second page, stays open.
        for (int day = 0; day < 2; day++) {
            boards.recordSuccess(board.id(), Instant.now(), 11, "full:2000-01-0" + (day + 1));
            checker.check(reload(board));
        }
        assertThat(stored(board).get("1001").closedAt()).isNotNull();
        assertThat(stored(board).get("1011").closedAt()).isNull();
    }

    // -------------------------------------------------------------------------------------------- helpers

    /** One page of an Eightfold site's India list, as its API answers a request carrying the session cookie. */
    private void stubEightfoldPage(String site, String host, int start, int count, List<long[]> idsAndPostedTs) {
        List<Map<String, Object>> positions = new ArrayList<>();
        for (long[] job : idsAndPostedTs) {
            positions.add(Map.of("id", job[0], "name", "Engineer " + job[0],
                    "locations", List.of("India, Karnataka, Bangalore"), "postedTs", job[1],
                    "department", "Software Engineering", "positionUrl", "/careers/job/" + job[0]));
        }
        String domain = host.substring(host.indexOf('.') + 1);
        fakeBoards.stubFor(get(urlPathEqualTo(site + "/api/pcsx/search"))
                .withCookie("_vs", equalTo(host))
                .withQueryParam("domain", equalTo(domain))
                .withQueryParam("location", equalTo("India"))
                .withQueryParam("start", equalTo(String.valueOf(start)))
                .willReturn(okJson(JSON.writeValueAsString(
                        Map.of("data", Map.of("count", count, "positions", positions))))));
    }

    private void stubEightfoldJob(String site, long id, String place, String html) {
        fakeBoards.stubFor(get(urlPathEqualTo(site + "/api/pcsx/position_details"))
                .withQueryParam("position_id", equalTo(String.valueOf(id)))
                .willReturn(okJson(JSON.writeValueAsString(Map.of("data", Map.of("id", id, "name", "Engineer " + id,
                        "locations", List.of(place), "efcustomTextEmploymentType", List.of("Full-Time"),
                        "jobDescription", html))))));
    }


    /** One page of a Workday site's India list (facet locationCountry=in), as its JSON API answers. */
    private void stubWorkdayPage(String api, int offset, int total, List<String[]> idsAndPostedOn) {
        List<Map<String, Object>> page = new ArrayList<>();
        for (String[] job : idsAndPostedOn) {
            page.add(Map.of("title", "Engineer " + job[0], "externalPath",
                    "/job/India-Bengaluru/Engineer-" + job[0] + "_" + job[0], "locationsText", "India, Bengaluru",
                    "postedOn", job[1]));
        }
        fakeBoards.stubFor(post(urlPathEqualTo(api + "/jobs"))
                .withRequestBody(matchingJsonPath("$.appliedFacets.locationCountry[0]", equalTo("in")))
                .withRequestBody(matchingJsonPath("$.offset", equalTo(String.valueOf(offset))))
                .willReturn(okJson(JSON.writeValueAsString(Map.of("total", total, "jobPostings", page)))));
    }

    /** Each test gets its own board and company, so content fingerprints never collide across tests. */
    private Board newBoard() {
        String token = "acme-" + UUID.randomUUID().toString().substring(0, 8);
        boards.insertIfAbsent(Source.GREENHOUSE, token, "Acme " + token);
        return boards.find(Source.GREENHOUSE, token).orElseThrow();
    }

    private Board reload(Board board) {
        return boards.findById(board.id()).orElseThrow();
    }

    private Map<String, Posting> stored(Board board) {
        Map<String, Posting> byExternalId = new LinkedHashMap<>();
        postings.findByBoard(board.id()).forEach(p -> byExternalId.put(p.externalId(), p));
        return byExternalId;
    }

    private static Job job(String id, Duration age) {
        return new Job(id, "Engineer " + id, Instant.now().minus(age).truncatedTo(ChronoUnit.SECONDS),
                "Build service " + id + " in Java and PostgreSQL.");
    }

    private static List<PostingDiscovered> discovered(Board board) {
        return EVENTS.stream()
                .map(EventEnvelope::payload)
                .filter(p -> p instanceof PostingDiscovered d && d.boardToken().equals(board.token()))
                .map(PostingDiscovered.class::cast)
                .toList();
    }

    private static List<PostingClosed> closedEvents() {
        return EVENTS.stream().map(EventEnvelope::payload)
                .filter(PostingClosed.class::isInstance).map(PostingClosed.class::cast).toList();
    }

    private static String path(Board board) {
        return "/v1/boards/" + board.token() + "/jobs";
    }

    /** Greenhouse list JSON. Content is HTML-escaped HTML, exactly as Greenhouse sends it. */
    private static String listJson(boolean withContent, Job... jobs) {
        List<Map<String, Object>> list = new ArrayList<>();
        for (Job j : jobs) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", Long.parseLong(j.id()));
            m.put("title", j.title());
            m.put("absolute_url", "https://boards.example.com/jobs/" + j.id());
            m.put("location", Map.of("name", "Bengaluru, India"));
            m.put("first_published", j.firstPublished().toString());
            if (withContent) {
                m.put("content", escapedHtml(j));
                m.put("departments", List.of(Map.of("name", "Engineering")));
            }
            list.add(m);
        }
        return JSON.writeValueAsString(Map.of("jobs", list, "meta", Map.of("total", list.size())));
    }

    private static String escapedHtml(Job job) {
        return "&lt;div class=&quot;content-intro&quot;&gt;We are Acme.&lt;/div&gt;&lt;p&gt;" + job.text() + "&lt;/p&gt;";
    }

    private void stubBaseline(Board board, Job... jobs) {
        fakeBoards.stubFor(get(urlPathEqualTo(path(board))).withQueryParam("content", equalTo("true"))
                .willReturn(okJson(listJson(true, jobs))));
    }

    /** The light list (no content). Stubs added later win, so this replaces earlier list stubs. */
    private void stubList(Board board, String etag, Job... jobs) {
        fakeBoards.stubFor(get(urlPathEqualTo(path(board))).withQueryParam("content", absent())
                .willReturn(okJson(listJson(false, jobs)).withHeader("ETag", etag)));
    }

    private void stubNotModified(Board board, String etag) {
        fakeBoards.stubFor(get(urlPathEqualTo(path(board))).withQueryParam("content", absent())
                .withHeader("If-None-Match", equalTo(etag))
                .willReturn(aResponse().withStatus(304)));
    }

    private void stubDetail(Board board, Job job) {
        String body = JSON.writeValueAsString(Map.of("id", Long.parseLong(job.id()), "content", escapedHtml(job),
                "departments", List.of(Map.of("name", "Engineering"))));
        fakeBoards.stubFor(get(urlPathEqualTo(path(board) + "/" + job.id())).willReturn(okJson(body)));
    }
}
