package io.github.yuvrajtiwary.earlybird.web;

import static org.assertj.core.api.Assertions.assertThat;

import jakarta.servlet.http.HttpServletResponse;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

/** Issue #184: Netlify's edge may keep exactly what browsers may keep for a year, and nothing else. */
class EdgeCachingTest {

    private static MockHttpServletResponse serve(String cacheControl, int status) throws Exception {
        MockHttpServletResponse response = new MockHttpServletResponse();
        new EdgeCaching().doFilter(new MockHttpServletRequest("GET", "/logos/mini/acme.com.png"), response,
                (request, served) -> {
                    HttpServletResponse http = (HttpServletResponse) served;
                    if (cacheControl != null) {
                        http.setHeader("Cache-Control", cacheControl);
                    }
                    http.setStatus(status);
                });
        return response;
    }

    @Test
    void aYearLongImmutableFileIsKeptOnNetlifysEdgeToo() throws Exception {
        String year = "max-age=31536000, public, immutable";
        assertThat(serve(year, 200).getHeader(EdgeCaching.NETLIFY)).isEqualTo(year);
    }

    @Test
    void pagesShortLivedFilesAndMissingFilesAreNot() throws Exception {
        assertThat(serve(null, 200).getHeader(EdgeCaching.NETLIFY)).isNull();              // a page
        assertThat(serve("max-age=86400, public", 200).getHeader(EdgeCaching.NETLIFY)).isNull(); // the stylesheet
        assertThat(serve(null, 404).getHeader(EdgeCaching.NETLIFY)).isNull();              // no such file
    }
}
