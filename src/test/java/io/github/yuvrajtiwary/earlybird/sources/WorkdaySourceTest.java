package io.github.yuvrajtiwary.earlybird.sources;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.equalToJson;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.matchingJsonPath;
import static com.github.tomakehurst.wiremock.client.WireMock.notFound;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import io.github.yuvrajtiwary.earlybird.persistence.Source;
import io.github.yuvrajtiwary.earlybird.sources.JobSource.FetchResult;
import io.github.yuvrajtiwary.earlybird.sources.SourceException.Kind;
import io.github.yuvrajtiwary.earlybird.support.Fixtures;
import io.github.yuvrajtiwary.earlybird.support.MutableClock;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import tools.jackson.databind.JsonNode;

/** Against real NVIDIA responses, trimmed, saved as fixtures (issue #110). */
class WorkdaySourceTest {

    @RegisterExtension
    static WireMockExtension wm = WireMockExtension.newInstance().options(wireMockConfig().dynamicPort()).build();

    private static final String TOKEN = "nvidia.wd5.NVIDIAExternalCareerSite";
    private static final String API = "/workday/nvidia.wd5/wday/cxs/nvidia/NVIDIAExternalCareerSite";
    private static final String INDIA = "2fcb99c455831013ea52b82135ba3266";
    /** 15:30 IST on 2 December. */
    private static final Instant NOW = Instant.parse("2026-12-02T10:00:00Z");
    /** The NVIDIA board's own day at {@link #NOW} (issue #155). */
    private static final LocalDate DAY = WorkdaySource.fullListDay(TOKEN, NOW);
    private static final String TODAY = "full:" + DAY;

    private WorkdaySource source;

    @BeforeEach
    void setUp() {
        // Production timeouts: these tests are about parsing, and a busy laptop can miss the 0.8 s of TestHttp.fast().
        // No gap between calls to a data centre here; the pacing tests below set one.
        source = new WorkdaySource(new SourceHttp(TestHttp.USER_AGENT), TestHttp.MAPPER,
                wm.baseUrl() + "/workday/{host}", Clock.fixed(NOW, ZoneOffset.UTC), Duration.ZERO);
        wm.stubFor(post(urlPathEqualTo(API + "/jobs")).withRequestBody(matchingJsonPath("$.appliedFacets", equalToJson("{}")))
                .willReturn(okJson(Fixtures.read("workday/nvidia-all-page.json"))));
        wm.stubFor(post(urlPathEqualTo(API + "/jobs"))
                .withRequestBody(matchingJsonPath("$.appliedFacets.locationHierarchy1[0]", equalTo(INDIA)))
                .withRequestBody(matchingJsonPath("$.offset", equalTo("0")))
                .willReturn(okJson(Fixtures.read("workday/nvidia-india-page.json"))));
        // Later pages carry no total, as on Workday; this one is the last.
        wm.stubFor(post(urlPathEqualTo(API + "/jobs"))
                .withRequestBody(matchingJsonPath("$.appliedFacets.locationHierarchy1[0]", equalTo(INDIA)))
                .withRequestBody(matchingJsonPath("$.offset", equalTo("20")))
                .willReturn(okJson("""
                        {"total": 0, "jobPostings": [{"title": "Software Engineering Intern",
                          "externalPath": "/job/India-Bengaluru/Software-Engineering-Intern_JR2000001-1",
                          "locationsText": "India, Bengaluru", "postedOn": "Posted 30+ Days Ago"}]}""")));
    }

    private FetchResult.Jobs fetch(String etag) {
        return (FetchResult.Jobs) source.fetch(TOKEN, etag, false);
    }

    @Test
    void theFirstCheckListsEveryIndiaJobWithDirectLinksAndPlaces() {
        FetchResult.Jobs listed = fetch(null);

        assertThat(listed.complete()).isTrue();
        assertThat(listed.etag()).isEqualTo(TODAY);
        assertThat(listed.jobs()).hasSize(21);
        SourceJob first = listed.jobs().getFirst();
        assertThat(first.externalId()).isEqualTo("JR2030586");
        assertThat(first.title()).isEqualTo("Senior Data Platform Engineer");
        assertThat(first.url()).isEqualTo(wm.baseUrl()
                + "/workday/nvidia.wd5/NVIDIAExternalCareerSite/job/India-Pune/Senior-Data-Platform-Engineer_JR2030586");
        assertThat(first.locationRaw()).isEqualTo("India, Pune");
        assertThat(first.publishedAt()).isEqualTo(NOW);
        assertThat(first.description()).isNull();
        assertThat(listed.jobs().get(3).locationRaw()).isEqualTo("India (2 locations)");
        assertThat(listed.jobs().get(6).publishedAt()).isEqualTo(NOW.minus(Duration.ofDays(1)));
        assertThat(listed.jobs().getLast().externalId()).isEqualTo("JR2000001-1");
        assertThat(listed.jobs().getLast().publishedAt()).isEqualTo(NOW.minus(Duration.ofDays(30)));
        // The facets once, then two pages of India.
        wm.verify(1, postRequestedFor(urlPathEqualTo(API + "/jobs"))
                .withRequestBody(matchingJsonPath("$.appliedFacets", equalToJson("{}"))));
        wm.verify(2, postRequestedFor(urlPathEqualTo(API + "/jobs"))
                .withRequestBody(matchingJsonPath("$.appliedFacets.locationHierarchy1[0]", equalTo(INDIA)))
                .withRequestBody(matchingJsonPath("$.limit", equalTo("20"))));
    }

    @Test
    void laterChecksTheSameDayReadOnlyTheNewestPageAndSayTheListIsPartial() {
        fetch(null);
        wm.resetRequests();

        FetchResult.Jobs listed = fetch(TODAY);

        // The first page ends with jobs 4-6 days old, so the second isn't needed; the facets are remembered.
        assertThat(listed.complete()).isFalse();
        assertThat(listed.etag()).isEqualTo(TODAY);
        assertThat(listed.jobs()).hasSize(20);
        wm.verify(1, postRequestedFor(urlPathEqualTo(API + "/jobs")));
    }

    @Test
    void aNewDayBringsAFullListAgain() {
        FetchResult.Jobs listed = fetch("full:" + DAY.minusDays(1));

        assertThat(listed.complete()).isTrue();
        assertThat(listed.etag()).isEqualTo(TODAY);
        assertThat(listed.jobs()).hasSize(21);
    }

    /**
     * Issue #155: a day stored under the old rule (midnight IST for every board) can be later than the board's own
     * day. The board then waits for its day to catch up, so the switch sends no burst of extra full lists.
     */
    @Test
    void aDayLaterThanTheBoardsOwnBringsNoExtraFullList() {
        fetch(null);
        wm.resetRequests();
        String stored = "full:" + DAY.plusDays(1);

        FetchResult.Jobs listed = fetch(stored);

        assertThat(listed.complete()).isFalse();
        assertThat(listed.etag()).isEqualTo(stored);
        wm.verify(1, postRequestedFor(urlPathEqualTo(API + "/jobs")));
        assertThat(WorkdaySource.fullListDue(null, DAY)).isTrue();
        assertThat(WorkdaySource.fullListDue("W/\"abc\"", DAY)).as("not ours").isTrue();
        assertThat(WorkdaySource.fullListDue("full:yesterday", DAY)).as("unreadable").isTrue();
    }

    /**
     * Issue #155: every board's day turns once every 24 hours, at its own minute, and the boards' days turn evenly
     * across the hours, so their full lists don't all come due at once.
     */
    @Test
    void eachBoardsDayTurnsOnceADayAndTheBoardsSpreadOverAllHours() {
        assertThat(WorkdaySource.fullListDay(TOKEN, NOW.plus(Duration.ofDays(1)))).isEqualTo(DAY.plusDays(1));

        int[] turnsPerHour = new int[24];
        for (int i = 0; i < 2400; i++) {
            String token = "tenant" + i + ".wd" + (i % 5 + 1) + ".Careers";
            Instant midnightIst = Instant.parse("2026-12-02T18:30:00Z");
            LocalDate before = WorkdaySource.fullListDay(token, midnightIst);
            int hour = 0;
            while (WorkdaySource.fullListDay(token, midnightIst.plus(Duration.ofHours(hour + 1))).equals(before)) {
                hour++;
            }
            turnsPerHour[hour]++;
        }
        // 100 boards an hour on average: none empty and none crowded.
        assertThat(Arrays.stream(turnsPerHour).boxed().toList()).allSatisfy(n -> assertThat(n).isBetween(50, 150));
    }

    @Test
    void aSiteWithNoJobsInIndiaListsNothing() {
        wm.stubFor(post(urlPathEqualTo("/workday/acme.wd1/wday/cxs/acme/Careers/jobs")).willReturn(okJson("""
                {"total": 3, "jobPostings": [], "facets": [{"facetParameter": "locationCountry", "values": [
                  {"descriptor": "United States of America", "id": "bc33", "count": 3}]}]}""")));

        FetchResult.Jobs listed = (FetchResult.Jobs) source.fetch("acme.wd1.Careers", null, false);
        FetchResult.Jobs later = (FetchResult.Jobs) source.fetch("acme.wd1.Careers", listed.etag(), false);

        assertThat(listed.jobs()).isEmpty();
        assertThat(listed.complete()).isTrue();
        assertThat(later.jobs()).isEmpty();
        // Asked again, not answered from memory: only live answers count towards the guard on a sudden empty list.
        wm.verify(2, postRequestedFor(urlPathEqualTo("/workday/acme.wd1/wday/cxs/acme/Careers/jobs")));
    }

    /** A first page without a total must not end the list early: a cut list called whole would close jobs. */
    @Test
    void withoutATotalItKeepsPagingToAShortPage() {
        String api = "/workday/acme.wd1/wday/cxs/acme/Careers/jobs";
        wm.stubFor(post(urlPathEqualTo(api)).withRequestBody(matchingJsonPath("$.appliedFacets", equalToJson("{}")))
                .willReturn(okJson("""
                        {"jobPostings": [], "facets": [{"facetParameter": "locationCountry",
                          "values": [{"descriptor": "India", "id": "in"}]}]}""")));
        StringBuilder full = new StringBuilder("{\"jobPostings\": [");
        for (int i = 0; i < 20; i++) {
            full.append(i == 0 ? "" : ",").append("{\"title\": \"Engineer\", \"externalPath\": \"/job/Pune/Engineer_R")
                    .append(i).append("\", \"postedOn\": \"Posted 9 Days Ago\"}");
        }
        wm.stubFor(post(urlPathEqualTo(api)).withRequestBody(matchingJsonPath("$.appliedFacets.locationCountry[0]", equalTo("in")))
                .withRequestBody(matchingJsonPath("$.offset", equalTo("0"))).willReturn(okJson(full + "]}")));
        wm.stubFor(post(urlPathEqualTo(api)).withRequestBody(matchingJsonPath("$.appliedFacets.locationCountry[0]", equalTo("in")))
                .withRequestBody(matchingJsonPath("$.offset", equalTo("20"))).willReturn(okJson("""
                        {"jobPostings": [{"title": "Analyst", "externalPath": "/job/Pune/Analyst_R20", "postedOn": "Posted 9 Days Ago"}]}""")));

        FetchResult.Jobs listed = (FetchResult.Jobs) source.fetch("acme.wd1.Careers", null, false);

        assertThat(listed.jobs()).hasSize(21);
        assertThat(listed.complete()).isTrue();
        assertThat(listed.jobs().getFirst().locationRaw()).isEqualTo("India"); // no place listed: the filter says India
    }

    @Test
    void newJobsAreDescribedOneCallEachAndGoneOnesAreLeftOut() {
        wm.stubFor(get(urlPathEqualTo(API + "/job/India-Pune/Senior-Data-Platform-Engineer_JR2030586"))
                .willReturn(okJson(Fixtures.read("workday/nvidia-job.json"))));
        wm.stubFor(get(urlPathEqualTo(API + "/job/India-Mumbai/Senior-Solutions-Architect--Engagement-Management---NVIS_JR2030723"))
                .willReturn(notFound()));
        List<SourceJob> listed = fetch(null).jobs().subList(0, 2);

        List<SourceJob> described = source.describe(TOKEN, listed);

        assertThat(described).hasSize(1);
        SourceJob job = described.getFirst();
        assertThat(job.externalId()).isEqualTo("JR2030586");
        assertThat(job.description()).startsWith("Time type: Full time.").contains("NVIDIA").hasSizeGreaterThan(1000)
                .doesNotContain("<p>");
        assertThat(job.locationRaw()).isEqualTo("India, Pune");
        wm.verify(1, getRequestedFor(urlPathEqualTo(API + "/job/India-Pune/Senior-Data-Platform-Engineer_JR2030586")));
    }

    @Test
    void aJobInSeveralPlacesNamesThemAll() {
        JsonNode info = TestHttp.MAPPER.readTree("""
                {"location": "India, Bengaluru", "additionalLocations": ["India, Hyderabad", "India, Bengaluru"]}""");

        assertThat(WorkdaySource.places(info, "India (2 locations)")).isEqualTo("India, Bengaluru / India, Hyderabad");
        assertThat(WorkdaySource.places(TestHttp.MAPPER.readTree("{}"), "India (2 locations)"))
                .isEqualTo("India (2 locations)");
    }

    /** NVIDIA keeps India in its own location tree; most sites have a country facet, and a few only list sites. */
    @Test
    void indiaIsFoundAsACountryAsAPlaceInATreeOrAsCities() {
        assertThat(WorkdaySource.indiaFilter(TestHttp.MAPPER.readTree(Fixtures.read("workday/nvidia-all-page.json"))
                .path("facets"))).isEqualTo(Map.of("locationHierarchy1", List.of(INDIA)));
        assertThat(WorkdaySource.indiaFilter(TestHttp.MAPPER.readTree("""
                [{"facetParameter": "locations", "values": [{"descriptor": "India", "id": "site"}]},
                 {"facetParameter": "locationCountry", "values": [{"descriptor": "India", "id": "c4f7"}]}]""")))
                .isEqualTo(Map.of("locationCountry", List.of("c4f7")));
        assertThat(WorkdaySource.indiaFilter(TestHttp.MAPPER.readTree("""
                [{"facetParameter": "locations", "values": [{"descriptor": "IND - Bengaluru", "id": "blr"},
                  {"descriptor": "Indianapolis, IN", "id": "indy"}, {"descriptor": "Hyderabad, India", "id": "hyd"}]}]""")))
                .isEqualTo(Map.of("locations", List.of("blr", "hyd")));
        assertThat(WorkdaySource.indiaFilter(TestHttp.MAPPER.readTree("[]"))).isEmpty();
    }

    @Test
    void readsIdsPlacesAndAges() {
        assertThat(WorkdaySource.id("/job/India-Pune/Senior-Data-Platform-Engineer_JR2030586")).isEqualTo("JR2030586");
        assertThat(WorkdaySource.id("/job/US-CA/Senior-Applied-AI-Engineer_JR2021231-1")).isEqualTo("JR2021231-1");
        assertThat(WorkdaySource.id("/job/Bangalore/Engineer")).isEqualTo("Engineer");
        assertThat(WorkdaySource.listedPlace("3 Locations")).isEqualTo("India (3 locations)");
        assertThat(WorkdaySource.listedPlace(null)).isEqualTo("India");
        // Cardinal Health lists its India jobs by site code.
        assertThat(WorkdaySource.listedPlace("IND07")).isEqualTo("IND07, India");
        assertThat(WorkdaySource.places(TestHttp.MAPPER.readTree("{\"location\": \"IND07\"}"), "IND07, India"))
                .isEqualTo("IND07, India");
        assertThat(WorkdaySource.daysAgo("Posted Today")).isZero();
        assertThat(WorkdaySource.daysAgo("Posted Yesterday")).isEqualTo(1);
        assertThat(WorkdaySource.daysAgo("Posted 12 Days Ago")).isEqualTo(12);
        assertThat(WorkdaySource.daysAgo("Posted 30+ Days Ago")).isEqualTo(30);
        assertThat(WorkdaySource.daysAgo("Publié aujourd'hui")).isEqualTo(Integer.MAX_VALUE);
    }

    @Test
    void aTokenNeedsTenantDataCentreAndSite() {
        assertThat(source.source()).isEqualTo(Source.WORKDAY);
        assertThat(WorkdaySource.Site.of(TOKEN))
                .isEqualTo(new WorkdaySource.Site("nvidia", "nvidia.wd5", "NVIDIAExternalCareerSite"));
        for (String bad : new String[] {"nvidia", "nvidia.wd5", "nvidia.com.Careers", "../x.wd1.Careers"}) {
            assertThatThrownBy(() -> source.fetch(bad, null, false)).as(bad)
                    .isInstanceOfSatisfying(SourceException.class, e -> assertThat(e.kind()).isEqualTo(Kind.NOT_FOUND));
        }
    }

    // Issues #120 and #124: Workday limits a client across all its data centres, so the pace and the pause are shared.

    /** A site on wd1, another data centre than NVIDIA's wd5, with no jobs in India: one call per check. */
    private static final String OTHER = "acme.wd1.Careers";
    private static final String OTHER_API = "/workday/acme.wd1/wday/cxs/acme/Careers/jobs";

    private void stubOtherSite() {
        wm.stubFor(post(urlPathEqualTo(OTHER_API)).willReturn(okJson("""
                {"total": 3, "jobPostings": [], "facets": [{"facetParameter": "locationCountry", "values": [
                  {"descriptor": "United States of America", "id": "bc33", "count": 3}]}]}""")));
    }

    private WorkdaySource sourceWith(Clock clock, Duration gap) {
        return new WorkdaySource(new SourceHttp(TestHttp.USER_AGENT), TestHttp.MAPPER,
                wm.baseUrl() + "/workday/{host}", clock, gap);
    }

    /** NVIDIA's list now answers 429, Retry-After as given (or none). */
    private void nvidiaSays429(String retryAfter) {
        var answer = aResponse().withStatus(429);
        wm.stubFor(post(urlPathEqualTo(API + "/jobs")).atPriority(1)
                .willReturn(retryAfter == null ? answer : answer.withHeader("Retry-After", retryAfter)));
    }

    private void nvidiaAnswersAgain() {
        wm.removeStub(wm.getStubMappings().stream().filter(m -> Integer.valueOf(1).equals(m.getPriority()))
                .findFirst().orElseThrow());
    }

    private static void assertKind(Runnable call, Kind kind) {
        assertThatThrownBy(call::run).isInstanceOfSatisfying(SourceException.class,
                e -> assertThat(e.kind()).isEqualTo(kind));
    }

    /** Pausing: not sent, and the board learns how long the pause has left. */
    private static void assertPausedFor(Runnable call, Duration left) {
        assertThatThrownBy(call::run).isInstanceOfSatisfying(SourceException.class, e -> {
            assertThat(e.kind()).isEqualTo(Kind.DEFERRED);
            assertThat(e.retryAfter()).isEqualTo(left);
            assertThat(e).hasMessageContaining("not sent");
        });
    }

    @Test
    void callsToEveryWorkdaySiteShareOnePace() {
        stubOtherSite();
        WorkdaySource paced = sourceWith(Clock.fixed(NOW, ZoneOffset.UTC), Duration.ofMillis(300));
        long start = System.nanoTime();

        paced.fetch(TOKEN, null, false); // the facets, then two pages of India jobs: three calls to wd5
        paced.fetch(OTHER, null, false); // one call to wd1, which still waits its turn after them

        assertThat(Duration.ofNanos(System.nanoTime() - start)).isGreaterThanOrEqualTo(Duration.ofMillis(900));
    }

    @Test
    void a429PausesEveryWorkdaySiteWithoutSendingMoreCalls() {
        stubOtherSite();
        MutableClock clock = new MutableClock(NOW);
        WorkdaySource pausing = sourceWith(clock, Duration.ZERO);
        nvidiaSays429(null);

        assertKind(() -> pausing.fetch(TOKEN, null, false), Kind.RATE_LIMITED);
        clock.advance(Duration.ofSeconds(30));
        assertPausedFor(() -> pausing.fetch(OTHER, null, false), WorkdaySource.PAUSE.minusSeconds(30));
        wm.verify(1, postRequestedFor(urlPathEqualTo(API + "/jobs")));
        wm.verify(0, postRequestedFor(urlPathEqualTo(OTHER_API)));

        clock.advance(WorkdaySource.PAUSE.minusSeconds(30));
        assertThat(((FetchResult.Jobs) pausing.fetch(OTHER, null, false)).jobs()).isEmpty();
        wm.verify(1, postRequestedFor(urlPathEqualTo(OTHER_API)));
    }

    @Test
    void thePauseDoublesWhile429sKeepComingAndAnAnsweredCallResetsIt() {
        stubOtherSite();
        MutableClock clock = new MutableClock(NOW);
        WorkdaySource pausing = sourceWith(clock, Duration.ZERO);
        nvidiaSays429(null);

        assertKind(() -> pausing.fetch(TOKEN, null, false), Kind.RATE_LIMITED); // 2 minutes
        clock.advance(WorkdaySource.PAUSE);
        assertKind(() -> pausing.fetch(TOKEN, null, false), Kind.RATE_LIMITED); // 4 minutes
        assertPausedFor(() -> pausing.fetch(OTHER, null, false), WorkdaySource.PAUSE.multipliedBy(2));

        clock.advance(WorkdaySource.PAUSE.multipliedBy(2));
        pausing.fetch(OTHER, null, false); // answered: the next 429 starts from 2 minutes again
        assertKind(() -> pausing.fetch(TOKEN, null, false), Kind.RATE_LIMITED);
        assertPausedFor(() -> pausing.fetch(OTHER, null, false), WorkdaySource.PAUSE);

        clock.advance(WorkdaySource.PAUSE);
        nvidiaAnswersAgain();
        assertThat(((FetchResult.Jobs) pausing.fetch(TOKEN, null, false)).jobs()).hasSize(21);
    }

    @Test
    void aLongerRetryAfterIsHonouredUpToTenMinutes() {
        stubOtherSite();
        MutableClock clock = new MutableClock(NOW);
        WorkdaySource pausing = sourceWith(clock, Duration.ZERO);

        nvidiaSays429("300");
        assertKind(() -> pausing.fetch(TOKEN, null, false), Kind.RATE_LIMITED);
        assertPausedFor(() -> pausing.fetch(OTHER, null, false), Duration.ofMinutes(5));

        clock.advance(Duration.ofMinutes(5));
        nvidiaAnswersAgain();
        nvidiaSays429("3600");
        assertKind(() -> pausing.fetch(TOKEN, null, false), Kind.RATE_LIMITED);
        assertPausedFor(() -> pausing.fetch(OTHER, null, false), WorkdaySource.MAX_PAUSE);
    }

    // Issue #226: a 429 slows every Workday call; answered calls ease the pace back.

    @Test
    void a429DoublesTheTimeBetweenCallsAndAnsweredCallsEaseItBack() {
        stubOtherSite();
        MutableClock clock = new MutableClock(NOW);
        WorkdaySource pacing = sourceWith(clock, Duration.ofMillis(8));
        nvidiaSays429(null);

        assertKind(() -> pacing.fetch(TOKEN, null, false), Kind.RATE_LIMITED);
        assertThat(pacing.currentGap()).isEqualTo(Duration.ofMillis(16));
        clock.advance(WorkdaySource.PAUSE);
        assertKind(() -> pacing.fetch(TOKEN, null, false), Kind.RATE_LIMITED);
        assertThat(pacing.currentGap()).isEqualTo(Duration.ofMillis(32));

        clock.advance(WorkdaySource.PAUSE.multipliedBy(2));
        for (int i = 1; i < WorkdaySource.EASE_AFTER; i++) {
            pacing.fetch(OTHER, null, false);
        }
        assertThat(pacing.currentGap()).as("not yet").isEqualTo(Duration.ofMillis(32));
        pacing.fetch(OTHER, null, false);
        assertThat(pacing.currentGap()).isEqualTo(Duration.ofMillis(24));
    }

    @Test
    void theTimeBetweenCallsNeverPassesFourSecondsNorDropsBelowTheLeast() {
        MutableClock clock = new MutableClock(NOW);
        WorkdaySource slow = sourceWith(clock, Duration.ofSeconds(3));
        nvidiaSays429(null);

        assertKind(() -> slow.fetch(TOKEN, null, false), Kind.RATE_LIMITED); // the first call goes at once
        assertThat(slow.currentGap()).isEqualTo(WorkdaySource.MAX_GAP);

        WorkdaySource unpaced = sourceWith(clock, Duration.ZERO);
        assertKind(() -> unpaced.fetch(TOKEN, null, false), Kind.RATE_LIMITED);
        assertThat(unpaced.currentGap()).isZero();
    }

    // Issue #226: work done before a 429 is kept, so a big site isn't read from its first page at every check.

    private static final String YESTERDAYS = "full:" + DAY.minusDays(1);

    /** NVIDIA's second India page answers 429; the facets and the first page still answer. */
    private void secondPageSays429() {
        wm.stubFor(post(urlPathEqualTo(API + "/jobs")).atPriority(1)
                .withRequestBody(matchingJsonPath("$.appliedFacets.locationHierarchy1[0]", equalTo(INDIA)))
                .withRequestBody(matchingJsonPath("$.offset", equalTo("20")))
                .willReturn(aResponse().withStatus(429)));
    }

    @Test
    void aFullListCutShortByA429KeepsItsPagesAndTheNextCheckGoesOnFromThere() {
        MutableClock clock = new MutableClock(NOW);
        WorkdaySource cut = sourceWith(clock, Duration.ZERO);
        secondPageSays429();

        FetchResult.Jobs first = (FetchResult.Jobs) cut.fetch(TOKEN, YESTERDAYS, false);

        assertThat(first.jobs()).hasSize(20);
        assertThat(first.complete()).as("cut short, so it closes nothing").isFalse();
        assertThat(first.etag()).as("the day's full list is still due").isEqualTo(YESTERDAYS);

        clock.advance(WorkdaySource.PAUSE);
        nvidiaAnswersAgain();
        wm.resetRequests();
        FetchResult.Jobs second = (FetchResult.Jobs) cut.fetch(TOKEN, first.etag(), false);

        assertThat(second.jobs()).hasSize(21);
        assertThat(second.complete()).isTrue();
        assertThat(second.etag()).isEqualTo(TODAY);
        // Not the facets again: page 0 for the total as it is now (issue #241), then the page the 429 stopped at.
        wm.verify(2, postRequestedFor(urlPathEqualTo(API + "/jobs")));
        wm.verify(1, postRequestedFor(urlPathEqualTo(API + "/jobs"))
                .withRequestBody(matchingJsonPath("$.appliedFacets.locationHierarchy1[0]", equalTo(INDIA)))
                .withRequestBody(matchingJsonPath("$.offset", equalTo("0"))));
        wm.verify(1, postRequestedFor(urlPathEqualTo(API + "/jobs")).withRequestBody(matchingJsonPath("$.offset", equalTo("20"))));
    }

    // Issue #241: a list resumed after a 429 has moved since it was cut.

    private static final String MOVING = "beta.wd3.Jobs";
    private static final String MOVING_API = "/workday/beta.wd3/wday/cxs/beta/Jobs/jobs";
    private static final String MOVING_YESTERDAYS = "full:" + WorkdaySource.fullListDay(MOVING, NOW).minusDays(1);

    /** The moving site's India list is {@code ids}, newest first, in pages of 20; the page {@code cutAt} answers 429. */
    private void movingSiteLists(List<String> ids, int cutAt) {
        wm.getStubMappings().stream().filter(m -> MOVING_API.equals(m.getRequest().getUrlPath())).toList()
                .forEach(wm::removeStub);
        wm.stubFor(post(urlPathEqualTo(MOVING_API)).withRequestBody(matchingJsonPath("$.appliedFacets", equalToJson("{}")))
                .willReturn(okJson("""
                        {"jobPostings": [], "facets": [{"facetParameter": "locationCountry",
                          "values": [{"descriptor": "India", "id": "in"}]}]}""")));
        for (int page = 0; page * 20 < ids.size(); page++) {
            var request = post(urlPathEqualTo(MOVING_API))
                    .withRequestBody(matchingJsonPath("$.appliedFacets.locationCountry[0]", equalTo("in")))
                    .withRequestBody(matchingJsonPath("$.offset", equalTo(String.valueOf(page * 20))));
            if (page == cutAt) {
                wm.stubFor(request.willReturn(aResponse().withStatus(429)));
                continue;
            }
            StringBuilder body = new StringBuilder("{");
            if (page == 0) {
                body.append("\"total\": ").append(ids.size()).append(", "); // only the first page says it
            }
            body.append("\"jobPostings\": [");
            List<String> onPage = ids.subList(page * 20, Math.min(ids.size(), page * 20 + 20));
            for (int i = 0; i < onPage.size(); i++) {
                body.append(i == 0 ? "" : ",").append("{\"title\": \"Engineer\", \"externalPath\": \"/job/Pune/Engineer_")
                        .append(onPage.get(i)).append("\", \"postedOn\": \"Posted 9 Days Ago\"}");
            }
            wm.stubFor(request.willReturn(okJson(body + "]}")));
        }
    }

    private static List<String> ids(String prefix, int from, int to) {
        return java.util.stream.IntStream.range(from, to).mapToObj(i -> prefix + i).toList();
    }

    @Test
    void aResumedListReadsOnToTheTotalAsItIsNowNotAsItWasWhenCut() {
        MutableClock clock = new MutableClock(NOW);
        WorkdaySource cut = sourceWith(clock, Duration.ZERO);
        movingSiteLists(ids("R", 0, 40), 1); // two full pages; the second answers 429
        FetchResult.Jobs first = (FetchResult.Jobs) cut.fetch(MOVING, MOVING_YESTERDAYS, false);
        assertThat(first.complete()).isFalse();

        // Three jobs posted since push R37-R39 onto a third page, past the 40 the first page said then.
        List<String> now = new java.util.ArrayList<>(ids("N", 0, 3));
        now.addAll(ids("R", 0, 40));
        movingSiteLists(now, -1);
        clock.advance(WorkdaySource.PAUSE);
        FetchResult.Jobs second = (FetchResult.Jobs) cut.fetch(MOVING, first.etag(), false);

        assertThat(second.complete()).isTrue();
        assertThat(second.jobs()).extracting(SourceJob::externalId).containsExactlyInAnyOrderElementsOf(now);
    }

    @Test
    void aResumedListGoesOnFromAPageBackSoJobsMovedUpByClosingOnesAreRead() {
        MutableClock clock = new MutableClock(NOW);
        WorkdaySource cut = sourceWith(clock, Duration.ZERO);
        movingSiteLists(ids("R", 0, 60), 2); // three full pages; the third answers 429
        FetchResult.Jobs first = (FetchResult.Jobs) cut.fetch(MOVING, MOVING_YESTERDAYS, false);
        assertThat(first.jobs()).hasSize(40);

        // R0-R2 closed since, so R40-R42 moved up from the third page onto the second, which was read before.
        movingSiteLists(ids("R", 3, 60), -1);
        clock.advance(WorkdaySource.PAUSE);
        FetchResult.Jobs second = (FetchResult.Jobs) cut.fetch(MOVING, first.etag(), false);

        assertThat(second.complete()).isTrue();
        assertThat(second.jobs()).extracting(SourceJob::externalId).containsAll(ids("R", 3, 60))
                .doesNotHaveDuplicates();
    }

    @Test
    void aResumedListThatMovedMoreThanAPageClosesNothingAndReadsNothingPastTheEnd() {
        MutableClock clock = new MutableClock(NOW);
        WorkdaySource cut = sourceWith(clock, Duration.ZERO);
        movingSiteLists(ids("R", 0, 100), 4); // stopped at the fifth page
        FetchResult.Jobs first = (FetchResult.Jobs) cut.fetch(MOVING, MOVING_YESTERDAYS, false);

        // Half the jobs closed since: three pages now, and R80-R89, never read, moved onto the second, not read again.
        movingSiteLists(ids("R", 50, 100), -1);
        clock.advance(WorkdaySource.PAUSE);
        wm.resetRequests();
        FetchResult.Jobs second = (FetchResult.Jobs) cut.fetch(MOVING, first.etag(), false);

        assertThat(second.complete()).as("it can't tell what it missed, so it closes nothing").isFalse();
        assertThat(second.etag()).as("the day's full list is done").isEqualTo("full:" + WorkdaySource.fullListDay(MOVING, NOW));
        assertThat(second.jobs()).extracting(SourceJob::externalId).containsAll(ids("R", 90, 100));
        wm.verify(2, postRequestedFor(urlPathEqualTo(MOVING_API))); // page 0, then the last page; nothing past it
        wm.verify(1, postRequestedFor(urlPathEqualTo(MOVING_API)).withRequestBody(matchingJsonPath("$.offset", equalTo("40"))));
    }

    @Test
    void aBoardsFirstListAndAListThatReadNothingStillFail() {
        MutableClock clock = new MutableClock(NOW);
        WorkdaySource cut = sourceWith(clock, Duration.ZERO);
        secondPageSays429();

        // A first list is never split: the jobs it left out would come back later looking new.
        assertKind(() -> cut.fetch(TOKEN, null, false), Kind.RATE_LIMITED);

        clock.advance(WorkdaySource.PAUSE);
        nvidiaAnswersAgain();
        nvidiaSays429(null);
        assertKind(() -> cut.fetch(TOKEN, YESTERDAYS, false), Kind.RATE_LIMITED);
    }

    @Test
    void aListCutShortOnOneDayStartsAgainOnTheNext() {
        MutableClock clock = new MutableClock(NOW);
        WorkdaySource cut = sourceWith(clock, Duration.ZERO);
        secondPageSays429();
        cut.fetch(TOKEN, YESTERDAYS, false);

        clock.advance(Duration.ofDays(1));
        nvidiaAnswersAgain();
        wm.resetRequests();
        FetchResult.Jobs listed = (FetchResult.Jobs) cut.fetch(TOKEN, YESTERDAYS, false);

        assertThat(listed.complete()).isTrue();
        assertThat(listed.jobs()).hasSize(21);
        assertThat(listed.etag()).isEqualTo("full:" + DAY.plusDays(1));
        wm.verify(3, postRequestedFor(urlPathEqualTo(API + "/jobs"))); // the facets and both pages, from the start
    }

    @Test
    void describingStopsAtA429AndKeepsTheJobsItDescribed() {
        MutableClock clock = new MutableClock(NOW);
        WorkdaySource describing = sourceWith(clock, Duration.ZERO);
        List<SourceJob> listed = ((FetchResult.Jobs) describing.fetch(TOKEN, null, false)).jobs();
        String pune = API + "/job/India-Pune/Senior-Data-Platform-Engineer_JR2030586";
        String mumbai = API + "/job/India-Mumbai/Senior-Solutions-Architect--Engagement-Management---NVIS_JR2030723";
        String third = API + listed.get(2).url().substring(listed.get(2).url().indexOf("/job/"));
        wm.stubFor(get(urlPathEqualTo(pune)).willReturn(okJson(Fixtures.read("workday/nvidia-job.json"))));
        wm.stubFor(get(urlPathEqualTo(mumbai)).willReturn(aResponse().withStatus(429)));
        SourceJob known = listed.get(3);
        known = new SourceJob(known.externalId(), known.title(), known.url(), known.locationRaw(), known.departments(),
                known.publishedAt(), "Known.");

        List<SourceJob> described = describing.describe(TOKEN, List.of(listed.get(0), listed.get(1), listed.get(2), known));

        assertThat(described).extracting(SourceJob::externalId).containsExactly("JR2030586", known.externalId());
        assertThat(described.getFirst().description()).contains("NVIDIA");
        wm.verify(0, getRequestedFor(urlPathEqualTo(third))); // not asked during the pause

        clock.advance(WorkdaySource.PAUSE);
        assertKind(() -> describing.describe(TOKEN, List.of(listed.get(1))), Kind.RATE_LIMITED); // nothing described
    }
}
