package io.github.yuvrajtiwary.earlybird.sources;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import io.github.yuvrajtiwary.earlybird.persistence.Source;
import io.github.yuvrajtiwary.earlybird.sources.JobSource.FetchResult;
import io.github.yuvrajtiwary.earlybird.sources.SourceException.Kind;
import io.github.yuvrajtiwary.earlybird.support.Fixtures;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

/** Issue #195: a Zoho Recruit careers page, in the shape of a real one, saved as a fixture. */
class ZohoRecruitSourceTest {

    @RegisterExtension
    static WireMockExtension wm = WireMockExtension.newInstance().options(wireMockConfig().dynamicPort()).build();

    private static final String HOST = "acme.zohorecruit.in";

    private ZohoRecruitSource source;

    @BeforeEach
    void setUp() {
        source = new ZohoRecruitSource(new SourceHttp(TestHttp.USER_AGENT), TestHttp.MAPPER, wm.baseUrl() + "/zoho/{host}");
    }

    private List<SourceJob> fetch(String page) {
        wm.stubFor(get(urlPathEqualTo("/zoho/" + HOST + "/jobs/Careers"))
                .willReturn(aResponse().withStatus(200).withHeader("Content-Type", "text/html;charset=UTF-8").withBody(page)));
        return ((FetchResult.Jobs) source.fetch(HOST, null, false)).jobs();
    }

    @Test
    void readsTheJobsFromTheHiddenInputWithLinksToTheRealSite() {
        List<SourceJob> jobs = fetch(Fixtures.read("zoho/careers-page.html"));

        // The id-less job and the filled one ("Publish":false) are left out.
        assertThat(jobs).extracting(SourceJob::externalId).containsExactly("668572000021002942",
                "668572000021003001", "668572000021003100", "668572000021003200", "668572000021003400");
        SourceJob first = jobs.getFirst();
        assertThat(first.title()).isEqualTo("Software Engineer I (Java)");
        assertThat(first.url()).isEqualTo(
                "https://acme.zohorecruit.in/jobs/Careers/668572000021002942/Software-Engineer-I-Java?source=CareerSite");
        assertThat(first.locationRaw()).isEqualTo("Bengaluru, Karnataka, India");
        assertThat(first.publishedAt()).isEqualTo(Instant.parse("2026-12-01T18:30:00Z")); // 2 Dec, midnight in India
        assertThat(first.departments()).isEmpty();
        wm.verify(getRequestedFor(urlPathEqualTo("/zoho/" + HOST + "/jobs/Careers")));
    }

    @Test
    void theExperienceAndJobTypeLeadThePlainTextDescription() {
        List<SourceJob> jobs = fetch(Fixtures.read("zoho/careers-page.html"));

        assertThat(jobs.get(0).description()).startsWith("Experience required: 0-2 years.\nJob type: Full time.\n")
                .contains("Build APIs in Java & Spring Boot.", "Work with Kafka").doesNotContain("<p>", "&amp;");
        assertThat(jobs.get(1).description()).startsWith("Experience required: Fresher.\nJob type: Internship.")
                .contains("Women's returnship");
        assertThat(jobs.get(2).description()).startsWith("Experience required: 8+ Years.");
        // Nothing given: empty, not null, so the job is still tagged (from its title) and announced (issue #201).
        assertThat(jobs.get(3).description()).isEmpty();
    }

    @Test
    void placesKeepTheCountryAndSayRemoteAndOddValuesAreTolerated() {
        List<SourceJob> jobs = fetch(Fixtures.read("zoho/careers-page.html"));

        assertThat(jobs.get(1).locationRaw()).isEqualTo("India · Remote"); // no city or state
        assertThat(jobs.get(1).publishedAt()).isNull(); // no date
        assertThat(jobs.get(2).locationRaw()).isEqualTo("Austin, Texas, United States");
        // No Posting_Title: the opening's own name. A city named like its state once, then the job's other cities.
        // A date not in ISO form: unknown.
        assertThat(jobs.get(3).title()).isEqualTo("QA Engineer");
        assertThat(jobs.get(3).locationRaw()).isEqualTo("Pune / Hyderabad, India");
        assertThat(jobs.get(3).publishedAt()).isNull();
        // A raw ">" inside the list, a "." for a state, a title escaped twice with a non-breaking space.
        assertThat(jobs.get(4).locationRaw()).isEqualTo("India > Bangalore Urban");
        assertThat(jobs.get(4).title()).isEqualTo("R&D Engineer");
        assertThat(jobs.get(4).url()).endsWith("/668572000021003400/R-D-Engineer?source=CareerSite");
    }

    @Test
    void aPageWithoutAJobsListIsABadResponseAndAnEmptyListIsNoJobs() {
        assertThatThrownBy(() -> fetch("<html><body>Maintenance</body></html>"))
                .isInstanceOf(SourceException.class).extracting(e -> ((SourceException) e).kind())
                .isEqualTo(Kind.BAD_RESPONSE);
        // Attributes in any order and either quote.
        assertThat(fetch("<input id='jobs' type=hidden value='[]'>")).isEmpty();
        assertThat(ZohoRecruitSource.jobsList("<input id=\"other\" value=\"1\"><INPUT value=\"[2]\" ID=\"jobs\"/>"))
                .isEqualTo("[2]");
    }

    @Test
    void onlyZohoRecruitHostsAreAsked() {
        for (String token : List.of("evil.example.com", "acme.zohorecruit.in/../x", "acme", "")) {
            assertThatThrownBy(() -> source.fetch(token, null, false)).as(token)
                    .isInstanceOf(SourceException.class).extracting(e -> ((SourceException) e).kind())
                    .isEqualTo(Kind.NOT_FOUND);
        }
        assertThat(ZohoRecruitSource.HOST.matcher("indiumsoft.zohorecruit.com").matches()).isTrue();
        assertThat(source.source()).isEqualTo(Source.ZOHO);
    }

    @Test
    void aTitleOfOnlySymbolsLinksToTheJobById() {
        assertThat(ZohoRecruitSource.url("https://acme.zohorecruit.in", "42", "C++ / C#"))
                .isEqualTo("https://acme.zohorecruit.in/jobs/Careers/42/C-C?source=CareerSite");
        assertThat(ZohoRecruitSource.url("https://acme.zohorecruit.in", "42", "++"))
                .isEqualTo("https://acme.zohorecruit.in/jobs/Careers/42?source=CareerSite");
    }
}
