package io.github.yuvrajtiwary.earlybird.alerts;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import io.github.yuvrajtiwary.earlybird.persistence.AlertRepository;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import org.junit.jupiter.api.Test;

/** Without Redis, the cap is counted in Postgres. */
class DailyCapsTest {

    private final AlertRepository alerts = mock(AlertRepository.class);
    private final DailyCaps caps = new DailyCaps(null, null, alerts,
            Clock.fixed(Instant.parse("2026-12-04T10:00:00Z"), ZoneOffset.UTC));

    /**
     * Issue #188: the notifier claims the alert ("sending") before asking, so the count already holds the alert being
     * checked. A cap of 3 allows the 3rd alert of the day and refuses the 4th.
     */
    @Test
    void theCountIncludesTheAlertBeingCheckedSoTheCapItselfIsAllowed() {
        when(alerts.countInstantSentSince(eq(7L), any())).thenReturn(3);
        assertThat(caps.tryReserve(7, 3)).isTrue();

        when(alerts.countInstantSentSince(eq(7L), any())).thenReturn(4);
        assertThat(caps.tryReserve(7, 3)).isFalse();
    }
}
