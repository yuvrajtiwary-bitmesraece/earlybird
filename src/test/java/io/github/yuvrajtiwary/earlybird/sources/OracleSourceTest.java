package io.github.yuvrajtiwary.earlybird.sources;

import static com.github.tomakehurst.wiremock.client.WireMock.containing;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.matching;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import io.github.yuvrajtiwary.earlybird.persistence.Source;
import io.github.yuvrajtiwary.earlybird.sources.JobSource.FetchResult;
import io.github.yuvrajtiwary.earlybird.sources.SourceException.Kind;
import io.github.yuvrajtiwary.earlybird.support.Fixtures;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

/** Against real Oracle careers responses, trimmed, saved as fixtures (issue #150). */
class OracleSourceTest {

    @RegisterExtension
    static WireMockExtension wm = WireMockExtension.newInstance().options(wireMockConfig().dynamicPort()).build();

    private static final String TOKEN = "CX_45001.eeho.fa.us2.oraclecloud.com";
    private static final String SITE = "/oracle/eeho.fa.us2.oraclecloud.com";
    private static final String LIST = SITE + "/hcmRestApi/resources/latest/recruitingCEJobRequisitions";
    private static final String DETAIL = SITE + "/hcmRestApi/resources/latest/recruitingCEJobRequisitionDetails";
    private static final String INDIA = "300000000106947";
    /** 15:30 IST on 2 December: the India list's newest jobs were posted on 1 and 2 December. */
    private static final Instant NOW = Instant.parse("2026-12-02T10:00:00Z");

    private OracleSource source(Instant now) {
        return new OracleSource(new SourceHttp(TestHttp.USER_AGENT), TestHttp.MAPPER, wm.baseUrl() + "/oracle/{host}",
                Clock.fixed(now, ZoneOffset.UTC));
    }

    @BeforeEach
    void setUp() {
        // Without a location filter: the facets, where India has an id.
        wm.stubFor(get(urlPathEqualTo(LIST)).atPriority(5)
                .withQueryParam("finder", matching("findReqs;siteNumber=CX_45001,facetsList=LOCATIONS,limit=25,"
                        + "offset=0,sortBy=POSTING_DATES_DESC"))
                .willReturn(okJson(Fixtures.read("oracle/oracle-facets.json"))));
        for (int page = 0; page <= 1; page++) {
            wm.stubFor(get(urlPathEqualTo(LIST)).atPriority(1)
                    .withQueryParam("onlyData", matching("true"))
                    .withQueryParam("finder", containing("offset=" + page * 25 + ",selectedLocationsFacet=" + INDIA))
                    .willReturn(okJson(Fixtures.read("oracle/oracle-india-page" + page + ".json"))));
        }
    }

    @Test
    void theFirstCheckOfTheDayReadsTheWholeIndiaList() {
        var result = (FetchResult.Jobs) source(NOW).fetch(TOKEN, null, true);

        assertThat(result.jobs()).hasSize(27);
        assertThat(result.complete()).isTrue();
        assertThat(result.etag()).isEqualTo("full:2026-12-02/2"); // 15:30 IST, the day's third part
        SourceJob first = result.jobs().getFirst();
        assertThat(first.externalId()).isEqualTo("340054");
        assertThat(first.title()).isEqualTo("Principal Product Manager - Oracle APEX Technical Evangelist");
        assertThat(first.url())
                .isEqualTo(wm.baseUrl() + SITE + "/hcmUI/CandidateExperience/en/sites/CX_45001/job/340054");
        assertThat(first.locationRaw()).isEqualTo("HYDERABAD, TELANGANA, India / BENGALURU, KARNATAKA, India");
        assertThat(first.publishedAt()).isEqualTo("2026-12-01T18:30:00Z"); // 2 December, midnight IST
        assertThat(first.description()).isNull(); // one call per new job, later
        assertThat(result.jobs().getLast().locationRaw()).isEqualTo("Noida");
    }

    @Test
    void aLaterCheckReadsOnlyTheNewestPageAndClosesNothing() {
        Instant fourth = Instant.parse("2026-12-04T10:00:00Z"); // the newest page's jobs are now 2+ days old
        OracleSource oracle = source(fourth);
        oracle.fetch(TOKEN, null, false); // the day's full list, which also learns India's id

        var result = (FetchResult.Jobs) oracle.fetch(TOKEN, "full:2026-12-04/2", false);

        assertThat(result.jobs()).hasSize(25);
        assertThat(result.complete()).isFalse();
        assertThat(result.etag()).isEqualTo("full:2026-12-04/2");
        wm.verify(1, getRequestedFor(urlPathEqualTo(LIST)).withQueryParam("finder", containing("offset=25,")));
        wm.verify(1, getRequestedFor(urlPathEqualTo(LIST)).withQueryParam("finder", matching(".*offset=0,sortBy.*")));
    }

    /**
     * Issue #224: a job that goes live dated days back sorts below the newest page, so only a full list finds it; one
     * every six hours finds it at most six hours late, not a day. A list from earlier the same day, or the old
     * once-a-day mark, is due again.
     */
    @Test
    void theWholeListIsReadAgainInEachQuarterOfTheDay() {
        Instant fourth = Instant.parse("2026-12-04T10:00:00Z"); // 15:30 IST
        OracleSource oracle = source(fourth);

        for (String earlier : new String[] {"full:2026-12-04/1", "full:2026-12-04", "full:2026-12-03/2", null}) {
            var result = (FetchResult.Jobs) oracle.fetch(TOKEN, earlier, false);

            assertThat(result.complete()).as(String.valueOf(earlier)).isTrue();
            assertThat(result.jobs()).as(String.valueOf(earlier)).hasSize(27);
            assertThat(result.etag()).isEqualTo("full:2026-12-04/2");
        }
    }

    @Test
    void theDaysQuartersStartAtMidnightSixNoonAndSixInIndia() {
        assertThat(OracleSource.fullListMark(Instant.parse("2026-12-03T18:29:59Z"))).isEqualTo("full:2026-12-03/3");
        assertThat(OracleSource.fullListMark(Instant.parse("2026-12-03T18:30:00Z"))).isEqualTo("full:2026-12-04/0");
        assertThat(OracleSource.fullListMark(Instant.parse("2026-12-04T00:29:59Z"))).isEqualTo("full:2026-12-04/0");
        assertThat(OracleSource.fullListMark(Instant.parse("2026-12-04T00:30:00Z"))).isEqualTo("full:2026-12-04/1");
        assertThat(OracleSource.fullListMark(Instant.parse("2026-12-04T06:30:00Z"))).isEqualTo("full:2026-12-04/2");
        assertThat(OracleSource.fullListMark(Instant.parse("2026-12-04T12:30:00Z"))).isEqualTo("full:2026-12-04/3");
    }

    @Test
    void aSiteWithNoJobsInIndiaListsNothing() {
        wm.stubFor(get(urlPathEqualTo("/oracle/abcd.fa.us2.oraclecloud.com/hcmRestApi/resources/latest/"
                + "recruitingCEJobRequisitions")).willReturn(okJson("""
                {"items": [{"TotalJobsCount": 4, "requisitionList": [], "locationsFacet": [
                  {"Id": 300000000106001, "Name": "United States", "TotalCount": 4}]}]}""")));

        var oracle = source(NOW);
        var result = (FetchResult.Jobs) oracle.fetch("CX_1.abcd.fa.us2.oraclecloud.com", null, false);
        var later = (FetchResult.Jobs) oracle.fetch("CX_1.abcd.fa.us2.oraclecloud.com", result.etag(), false);

        assertThat(result.jobs()).isEmpty();
        assertThat(result.complete()).isTrue();
        assertThat(later.jobs()).isEmpty();
        // Asked again, not answered from memory: only live answers count towards the guard on a sudden empty list.
        wm.verify(2, getRequestedFor(urlPathEqualTo("/oracle/abcd.fa.us2.oraclecloud.com/hcmRestApi/resources/latest/"
                + "recruitingCEJobRequisitions")));
    }

    @Test
    void describesAJobFromItsDetails() {
        wm.stubFor(get(urlPathEqualTo(DETAIL))
                .withQueryParam("finder", matching("ById;Id=\"346882\",siteNumber=CX_45001"))
                .willReturn(okJson(Fixtures.read("oracle/oracle-job.json"))));
        SourceJob listed = new SourceJob("346882", "Senior Python Developer", wm.baseUrl() + SITE
                + "/hcmUI/CandidateExperience/en/sites/CX_45001/job/346882", "BENGALURU, KARNATAKA, India", List.of(),
                Instant.parse("2026-12-01T18:30:00Z"), null);

        SourceJob described = source(NOW).describe(TOKEN, List.of(listed)).getFirst();

        assertThat(described.description()).startsWith("Job description").contains("0-2 years of experience")
                .doesNotContain("<");
        assertThat(described.locationRaw()).isEqualTo("BENGALURU, KARNATAKA, India / HYDERABAD, TELANGANA, India");
        assertThat(described.publishedAt()).isEqualTo("2026-12-02T13:57:21Z");
    }

    @Test
    void aJobThatClosedIsLeftOutAndADescribedOneIsKept() {
        wm.stubFor(get(urlPathEqualTo(DETAIL)).willReturn(okJson("{\"items\": [], \"count\": 0}")));
        String jobs = wm.baseUrl() + SITE + "/hcmUI/CandidateExperience/en/sites/CX_45001/job/";
        SourceJob gone = new SourceJob("1", "Engineer", jobs + "1", "Pune, India", List.of(), null, null);
        SourceJob already = new SourceJob("2", "Engineer", jobs + "2", "Pune, India", List.of(), null, "Known.");

        assertThat(source(NOW).describe(TOKEN, List.of(gone, already))).containsExactly(already);
    }

    @Test
    void theTokenIsTheSiteNumberThenAnOracleCloudHost() {
        assertThat(OracleSource.Site.of(TOKEN))
                .isEqualTo(new OracleSource.Site("CX_45001", "eeho.fa.us2.oraclecloud.com"));
        assertThat(OracleSource.Site.of("Honeywell.ibqbjb.fa.ocs.oraclecloud.com").number()).isEqualTo("Honeywell");
        assertThat(source(NOW).source()).isEqualTo(Source.ORACLE);
        for (String bad : new String[] {"CX_1.jobs.akamai.com", "CX_1", "CX-1.eeho.fa.us2.oraclecloud.com",
                "CX_1.../etc.oraclecloud.com", "", null}) {
            assertThatThrownBy(() -> OracleSource.Site.of(bad)).as(String.valueOf(bad))
                    .isInstanceOfSatisfying(SourceException.class, e -> assertThat(e.kind()).isEqualTo(Kind.NOT_FOUND));
        }
    }

    @Test
    void placesSayIndiaWhenTheSiteDoesNot() {
        assertThat(OracleSource.places("Site 7", TestHttp.MAPPER.readTree("[{\"Name\": \"Site 9\"}]")))
                .isEqualTo("Site 7 / Site 9, India");
        assertThat(OracleSource.places(null, TestHttp.MAPPER.readTree("[]"))).isNull();
        assertThat(OracleSource.indiaId(TestHttp.MAPPER.readTree("[{\"Id\": 5, \"Name\": \"INDIA\"}]"))).isEqualTo(5);
    }
}
