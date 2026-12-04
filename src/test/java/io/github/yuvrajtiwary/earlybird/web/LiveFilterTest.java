package io.github.yuvrajtiwary.earlybird.web;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.yuvrajtiwary.earlybird.poller.CatchUp;
import org.junit.jupiter.api.Test;

/** Issue #94: /live's filters, read from a query string anyone can edit. */
class LiveFilterTest {

    @Test
    void knownValuesAreKeptAndAnythingElseMeansNoFilter() {
        assertThat(LiveFilter.of("Backend", " INDIA ", "fresher", "  java   spring ")).isEqualTo(
                new LiveFilter("backend", "india", "fresher", "java spring"));
        assertThat(LiveFilter.of("other", "mars", "ceo", "   ")).isEqualTo(LiveFilter.NONE);
        assertThat(LiveFilter.of(null, null, null, null)).isEqualTo(LiveFilter.NONE);
        assertThat(LiveFilter.NONE.active()).isFalse();
        assertThat(LiveFilter.of(null, null, null, "x").active()).isTrue();
    }

    @Test
    void controlCharactersInTheSearchBecomeSpaces() {
        // Issue #193: Postgres text can't hold U+0000, so /live?q=%00 was a server error.
        assertThat(LiveFilter.of(null, null, null, "java\u0000spring\t\u0007").q()).isEqualTo("java spring");
        assertThat(LiveFilter.of(null, null, null, "\u0000")).isEqualTo(LiveFilter.NONE);
    }

    @Test
    void aLongSearchIsCutToSixtyCharacters() {
        assertThat(LiveFilter.of(null, null, null, "a".repeat(200)).q()).hasSize(LiveFilter.MAX_QUERY);
    }

    @Test
    void eachFilterBecomesPartOfTheQuery() {
        var india = LiveFilter.of("frontend", "india", "internship", "react").query();
        assertThat(india.roles()).containsExactly("frontend");
        assertThat(india.locationPattern()).isEqualTo(CatchUp.INDIA_LOCATION);
        assertThat(india.remote()).isFalse();
        assertThat(india.internship()).isTrue();
        assertThat(india.fresherFriendly()).isFalse();
        assertThat(india.text()).isEqualTo("react");

        var remote = LiveFilter.of(null, "remote", "fresher", null).query();
        assertThat(remote.roles()).isNull();
        assertThat(remote.locationPattern()).isNull();
        assertThat(remote.remote()).isTrue();
        assertThat(remote.fresherFriendly()).isTrue();
        assertThat(remote.seniorities()).isNull();
    }

    /** Issue #98: senior roles too, by the tagger's seniority. */
    @Test
    void seniorityLevelsMapToTheTaggersValues() {
        assertThat(LiveFilter.of(null, null, "Senior", null).query().seniorities()).containsExactly("senior");
        assertThat(LiveFilter.of(null, null, "staff", null).query().seniorities()).containsExactly("staff_plus");
        assertThat(LiveFilter.of(null, null, "junior", null).query().seniorities()).containsExactly("new_grad", "junior");
        assertThat(LiveFilter.of(null, null, "mid", null).query()).extracting(q -> q.seniorities(), q -> q.fresherFriendly())
                .containsExactly(java.util.List.of("mid"), false);
        // Every seniority level is offered in the filter, and every offered level means something.
        assertThat(LiveFilter.LEVELS.keySet()).containsAll(LiveFilter.SENIORITY.keySet());
        assertThat(LiveFilter.LEVELS.keySet()).allSatisfy(level -> assertThat(
                LiveFilter.SENIORITY.containsKey(level) || level.equals("fresher") || level.equals("internship")).isTrue());
    }

    /** Issue #169: the page parameter, and the pager's links, which keep only the filters that are set. */
    @Test
    void pagesAndTheirLinks() {
        assertThat(LiveFilter.page("3")).isEqualTo(3);
        assertThat(LiveFilter.page(" 2 ")).isEqualTo(2);
        for (String bad : new String[] {null, "", "abc", "-1", "2.5", "9999", "1e3"}) {
            assertThat(LiveFilter.page(bad)).as(String.valueOf(bad)).isEqualTo(1);
        }

        assertThat(LiveFilter.NONE.href(1)).isEqualTo("/live");
        assertThat(LiveFilter.NONE.href(2)).isEqualTo("/live?page=2");
        assertThat(LiveFilter.of("backend", "india", null, "C++ & Go").href(3))
                .isEqualTo("/live?role=backend&where=india&q=C%2B%2B+%26+Go&page=3");
    }
}
