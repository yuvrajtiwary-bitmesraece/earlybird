package io.github.yuvrajtiwary.earlybird.ops;

import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.github.yuvrajtiwary.earlybird.common.AdminAlerts;
import io.github.yuvrajtiwary.earlybird.persistence.BoardRepository;
import io.github.yuvrajtiwary.earlybird.persistence.MaintenanceRepository;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;

/** Issue #145: the nightly job keeps the database under the free plan's 500 MB. */
class MaintenanceServiceTest {

    private static final Instant NOW = Instant.parse("2026-12-02T22:00:00Z");
    private static final long MB = 1024 * 1024;

    private final MaintenanceRepository repository = mock(MaintenanceRepository.class);
    private final BoardRepository boards = mock(BoardRepository.class);
    private final AdminAlerts admin = mock(AdminAlerts.class);

    @SuppressWarnings("unchecked")
    private MaintenanceService maintenance() {
        ObjectProvider<AdminAlerts> alerts = mock(ObjectProvider.class);
        when(alerts.getIfAvailable()).thenReturn(admin);
        when(boards.findDisabled()).thenReturn(List.of());
        return new MaintenanceService(repository, boards, mock(ObjectProvider.class), mock(ObjectProvider.class),
                Clock.fixed(NOW, ZoneOffset.UTC), alerts);
    }

    @Test
    void aSmallDatabaseKeepsClosedJobsSixtyDaysAndNobodyIsTold() {
        when(repository.databaseBytes()).thenReturn(77 * MB);

        maintenance().run();

        verify(repository).deleteClosedPostings(NOW.minus(MaintenanceService.CLOSED_POSTINGS));
        verify(admin, never()).notifyOncePerDay(anyString(), anyString());
    }

    @Test
    void pastFourHundredMegabytesTheAdminIsTold() {
        when(repository.databaseBytes()).thenReturn(420 * MB);

        maintenance().run();

        verify(repository).deleteClosedPostings(NOW.minus(MaintenanceService.CLOSED_POSTINGS));
        verify(admin).notifyOncePerDay(eq("database-size"), contains("420 MB"));
    }

    @Test
    void pastFourHundredFiftyClosedJobsAreKeptTwoWeeks() {
        when(repository.databaseBytes()).thenReturn(460 * MB, 430 * MB); // before and after the cleanup

        maintenance().run();

        verify(repository).deleteClosedPostings(NOW.minus(MaintenanceService.CLOSED_POSTINGS_WHEN_FULL));
        verify(admin).notifyOncePerDay(eq("database-size"), contains("430 MB"));
    }

    /** Issue #207: a step that fails doesn't skip the rest, the size warning included. */
    @Test
    void aFailingStepDoesNotSkipTheRest() {
        when(repository.databaseBytes()).thenReturn(420 * MB);
        when(repository.deleteAlerts(org.mockito.ArgumentMatchers.any()))
                .thenThrow(new org.springframework.dao.QueryTimeoutException("timeout"));
        when(repository.deleteTicks(org.mockito.ArgumentMatchers.any())).thenReturn(7);

        MaintenanceService.Result result = maintenance().run();

        org.assertj.core.api.Assertions.assertThat(result.alerts()).isZero();
        org.assertj.core.api.Assertions.assertThat(result.ticks()).isEqualTo(7);
        verify(boards).findDisabled();
        verify(admin).notifyOncePerDay(eq("database-size"), contains("420 MB"));
    }
}
