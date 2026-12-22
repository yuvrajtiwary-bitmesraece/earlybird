package io.github.yuvrajtiwary.earlybird.sources;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import io.github.yuvrajtiwary.earlybird.persistence.BoardRepository;
import io.github.yuvrajtiwary.earlybird.persistence.Source;
import io.github.yuvrajtiwary.earlybird.sources.SeedBoards.SeedBoard;
import io.github.yuvrajtiwary.earlybird.sources.SourcesConfig.Applied;
import io.github.yuvrajtiwary.earlybird.sources.SourcesConfig.BoardKey;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** Issue #247: seed loading writes only boards that are new or whose domain changed. */
class SeedLoadingTest {

    private final BoardRepository boards = mock(BoardRepository.class);

    private Map<BoardKey, String> stored(BoardRepository.Stored... rows) {
        when(boards.findAllStored()).thenReturn(List.of(rows));
        return SourcesConfig.stored(boards);
    }

    @Test
    void anUnchangedSeedFileWritesNothing() {
        Map<BoardKey, String> stored = stored(
                new BoardRepository.Stored(Source.GREENHOUSE, "adyen", "adyen.com"),
                new BoardRepository.Stored(Source.LEVER, "100ms", null));

        Applied applied = SourcesConfig.apply(List.of(
                new SeedBoard(Source.GREENHOUSE, "adyen", "adyen.com", "Adyen"),
                new SeedBoard(Source.LEVER, "100ms", null, "100ms")), stored, boards);

        assertThat(applied).isEqualTo(new Applied(0, 0));
        verify(boards).findAllStored();
        verifyNoMoreInteractions(boards);
    }

    @Test
    void aNewBoardIsAddedAndAChangedDomainSet() {
        Map<BoardKey, String> stored = stored(
                new BoardRepository.Stored(Source.GREENHOUSE, "adyen", "adyen.example"),
                new BoardRepository.Stored(Source.LEVER, "100ms", null));
        when(boards.insertIfAbsent(any(), anyString(), anyString())).thenReturn(true);
        when(boards.updateDomain(any(), anyString(), anyString())).thenReturn(true);

        Applied applied = SourcesConfig.apply(List.of(
                new SeedBoard(Source.GREENHOUSE, "adyen", "adyen.com", "Adyen"),
                new SeedBoard(Source.LEVER, "100ms", "100ms.live", "100ms"),
                new SeedBoard(Source.ASHBY, "1password", "1password.com", "1Password")), stored, boards);

        assertThat(applied).isEqualTo(new Applied(1, 3));
        verify(boards).insertIfAbsent(Source.ASHBY, "1password", "1Password");
        verify(boards, never()).insertIfAbsent(Source.GREENHOUSE, "adyen", "Adyen");
        verify(boards, never()).insertIfAbsent(Source.LEVER, "100ms", "100ms");
        verify(boards).updateDomain(Source.GREENHOUSE, "adyen", "adyen.com");
        verify(boards).updateDomain(Source.LEVER, "100ms", "100ms.live");
        verify(boards).updateDomain(Source.ASHBY, "1password", "1password.com");
    }

    /** The same board in the seed file and the discovered file is written once. */
    @Test
    void aBoardListedTwiceIsWrittenOnce() {
        Map<BoardKey, String> stored = stored();
        when(boards.insertIfAbsent(any(), anyString(), anyString())).thenReturn(true);
        when(boards.updateDomain(any(), anyString(), anyString())).thenReturn(true);
        var seed = new SeedBoard(Source.WORKDAY, "adobe.wd5.external_experienced", "adobe.com", "Adobe");

        assertThat(SourcesConfig.apply(List.of(seed), stored, boards)).isEqualTo(new Applied(1, 1));
        assertThat(SourcesConfig.apply(List.of(seed), stored, boards)).isEqualTo(new Applied(0, 0));

        verify(boards).insertIfAbsent(Source.WORKDAY, "adobe.wd5.external_experienced", "Adobe");
        verify(boards).updateDomain(Source.WORKDAY, "adobe.wd5.external_experienced", "adobe.com");
    }

    /** A seed without a domain never clears one that's stored, as before. */
    @Test
    void aSeedWithoutADomainLeavesTheStoredOne() {
        Map<BoardKey, String> stored = stored(new BoardRepository.Stored(Source.KEKA, "acme", "acme.com"));

        assertThat(SourcesConfig.apply(List.of(new SeedBoard(Source.KEKA, "acme", null, "Acme")), stored, boards))
                .isEqualTo(new Applied(0, 0));
        verify(boards, never()).updateDomain(any(), anyString(), any());
    }
}
