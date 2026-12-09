package io.github.yuvrajtiwary.earlybird.sources;

import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.notFound;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.serverError;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static org.assertj.core.api.Assertions.assertThat;

import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import io.github.yuvrajtiwary.earlybird.persistence.Source;
import io.github.yuvrajtiwary.earlybird.sources.BoardValidator.Report;
import io.github.yuvrajtiwary.earlybird.sources.BoardValidator.Status;
import io.github.yuvrajtiwary.earlybird.sources.SeedBoards.SeedBoard;
import io.github.yuvrajtiwary.earlybird.support.Fixtures;
import java.net.URI;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

class BoardValidatorTest {

    @RegisterExtension
    static WireMockExtension wm = WireMockExtension.newInstance().options(wireMockConfig().dynamicPort()).build();

    @Test
    void reportsEachBoardsStatus() {
        wm.stubFor(get(urlPathEqualTo("/v1/boards/groww/jobs")).willReturn(okJson(Fixtures.read("greenhouse/groww-jobs.json"))));
        wm.stubFor(get(urlPathEqualTo("/posting-api/job-board/quiet")).willReturn(okJson("{\"jobs\": []}")));
        wm.stubFor(get(urlPathEqualTo("/v0/postings/gone")).withQueryParam("mode", equalTo("json")).willReturn(notFound()));
        wm.stubFor(get(urlPathEqualTo("/v1/boards/broken/jobs")).willReturn(serverError()));
        URI base = URI.create(wm.baseUrl());
        var validator = new BoardValidator(JobSources.create(TestHttp.fast(), TestHttp.MAPPER, base, base, base, base + "/keka/{tenant}",
                base + "/workday/{host}", base + "/eightfold/{host}", base + "/oracle/{host}", base + "/zoho/{host}",
                java.time.Clock.systemUTC()));

        List<Report> reports = validator.validate(List.of(
                new SeedBoard(Source.GREENHOUSE, "groww", null, "Groww"),
                new SeedBoard(Source.ASHBY, "quiet", null, "Quiet"),
                new SeedBoard(Source.LEVER, "gone", null, "Gone"),
                new SeedBoard(Source.GREENHOUSE, "broken", null, "Broken")));

        assertThat(reports).as(reports.toString()).extracting(Report::status)
                .containsExactly(Status.OK, Status.EMPTY, Status.NOT_FOUND, Status.ERROR);
        assertThat(reports.get(0).jobs()).isEqualTo(3);
        assertThat(reports.get(0).indiaOrRemoteJobs()).isEqualTo(3); // all three are in Bengaluru
        assertThat(reports).extracting(Report::validToken).containsExactly(true, true, false, false);
    }

    /** Issue #207: a source that throws is that board's error; it used to abort the whole validation. */
    @Test
    void aCheckThatCrashesIsThatBoardsError() {
        JobSources sources = org.mockito.Mockito.mock(JobSources.class);
        JobSource crashing = org.mockito.Mockito.mock(JobSource.class);
        org.mockito.Mockito.when(sources.get(Source.WORKDAY)).thenReturn(crashing);
        org.mockito.Mockito.when(crashing.fetch(org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.anyBoolean())).thenThrow(new IllegalStateException("parser bug"));

        List<Report> reports = new BoardValidator(sources).validate(List.of(
                new SeedBoard(Source.WORKDAY, "acme.wd1.Careers", null, "Acme")));

        assertThat(reports).extracting(Report::status).containsExactly(Status.ERROR);
        assertThat(reports.get(0).message()).contains("IllegalStateException");
    }

    /** Issue #165: agilon health's Workday places ("India_Gurgaon") were counted as neither India nor remote. */
    @Test
    void countsPlacesJoinedByUnderscores() {
        assertThat(BoardValidator.indiaOrRemote("India_Gurgaon")).isTrue();
        assertThat(BoardValidator.indiaOrRemote("India_Bangalore")).isTrue();
        assertThat(BoardValidator.indiaOrRemote("Burlington - MA")).isFalse();
        assertThat(BoardValidator.indiaOrRemote("Indianapolis")).isFalse();
        assertThat(BoardValidator.indiaOrRemote(null)).isFalse();
    }

    /**
     * Issue #171: the old case-insensitive {@code \bIN\b} rule treated English "in" and Indiana's state code as
     * India. Production already uses {@code CatchUp.isIndian}; the validator should too.
     */
    @Test
    void doesNotCountEnglishInOrIndianaAsIndia() {
        assertThat(BoardValidator.indiaOrRemote("Toronto (in-office)")).isFalse();
        assertThat(BoardValidator.indiaOrRemote("Work in office, London")).isFalse();
        assertThat(BoardValidator.indiaOrRemote("Indianapolis, IN")).isFalse();
    }

    @Test
    void countsIndiaCitiesAndRemoteLikeProduction() {
        assertThat(BoardValidator.indiaOrRemote("Pune, IN")).isTrue();
        assertThat(BoardValidator.indiaOrRemote("India_Gurgaon")).isTrue();
        assertThat(BoardValidator.indiaOrRemote("Lucknow")).isTrue();
        assertThat(BoardValidator.indiaOrRemote("Remote - Anywhere")).isTrue();
    }
}
