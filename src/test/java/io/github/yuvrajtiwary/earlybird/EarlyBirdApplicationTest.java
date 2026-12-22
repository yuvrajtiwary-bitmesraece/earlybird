package io.github.yuvrajtiwary.earlybird;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class EarlyBirdApplicationTest {

    private static final String PROPERTY = "com.zaxxer.hikari.aliveBypassWindowMs";
    private String before;

    @BeforeEach
    void remember() {
        before = System.getProperty(PROPERTY);
        System.clearProperty(PROPERTY);
    }

    @AfterEach
    void restore() {
        if (before == null) {
            System.clearProperty(PROPERTY);
        } else {
            System.setProperty(PROPERTY, before);
        }
    }

    /** Issue #222: a pooled connection is re-checked with a round trip only after 30 s idle, not 0.5 s. */
    @Test
    void pooledConnectionsAreReCheckedOnlyAfterThirtySecondsIdle() {
        EarlyBirdApplication.quietConnectionChecks();

        assertThat(System.getProperty(PROPERTY)).isEqualTo("30000");
    }

    @Test
    void anExplicitSettingWins() {
        System.setProperty(PROPERTY, "1000");

        EarlyBirdApplication.quietConnectionChecks();

        assertThat(System.getProperty(PROPERTY)).isEqualTo("1000");
    }
}
