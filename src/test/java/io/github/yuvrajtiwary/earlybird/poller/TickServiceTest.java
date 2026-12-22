package io.github.yuvrajtiwary.earlybird.poller;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.yuvrajtiwary.earlybird.persistence.Board;
import io.github.yuvrajtiwary.earlybird.persistence.Source;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.LongStream;
import org.junit.jupiter.api.Test;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.io.ClassPathResource;

class TickServiceTest {

    /**
     * Issue #5: every parallel board check holds a database connection, and the rest of the app (tagging,
     * matching, delivery, the website) needs some too. The tick must leave at least 2 of the pool for them.
     */
    @Test
    void parallelBoardChecksLeaveRoomInTheDatabasePool() throws Exception {
        var yaml = new YamlPropertySourceLoader().load("application", new ClassPathResource("application.yml")).getFirst();
        int poolSize = Integer.parseInt(String.valueOf(yaml.getProperty("spring.datasource.hikari.maximum-pool-size")));

        assertThat(poolSize).as("spec section 10: Hikari max 5").isEqualTo(5);
        assertThat(TickService.MAX_CONCURRENT_BOARDS).isBetween(1, poolSize - 2);
    }

    /**
     * Issue #149: a tick starts no new board checks after its time budget, so new boards' first checks can't run it
     * past its lock. The boards it didn't reach are deferred, not failed, and were never checked.
     */
    @Test
    void boardsWhoseTurnComesAfterTheBudgetWaitForTheNextTick() {
        List<Board> due = LongStream.rangeClosed(1, 10).mapToObj(id -> new Board(id, Source.WORKDAY, "t" + id, "Co",
                true, 720, null, null, null, 0, null, null, Instant.EPOCH, 0, null)).toList();
        AtomicLong nanos = new AtomicLong();
        long second = 1_000_000_000L;
        Set<Long> checked = ConcurrentHashMap.newKeySet();

        List<BoardCheckResult> results = TickService.checkWithin(due, board -> {
            checked.add(board.id());
            nanos.addAndGet(60 * second); // a slow first check: a whole list at one call a second
            return BoardCheckResult.notModified(board);
        }, nanos::get, 150 * second);

        assertThat(results).hasSize(10);
        List<BoardCheckResult> deferred = results.stream()
                .filter(r -> r.outcome() == BoardCheckResult.Outcome.DEFERRED).toList();
        assertThat(deferred).isNotEmpty().noneMatch(BoardCheckResult::failed);
        assertThat(deferred).allSatisfy(r -> assertThat(checked).doesNotContain(r.boardId()));
        assertThat(checked).hasSize(10 - deferred.size()).hasSizeGreaterThanOrEqualTo(TickService.MAX_CONCURRENT_BOARDS);
    }

    /**
     * Issue #226: Workday boards take turns, since their calls do anyway; the other slots stay free for other
     * platforms' boards meanwhile.
     */
    @Test
    void workdayBoardsTakeTurnsWhileOtherBoardsUseTheOtherSlots() {
        List<Board> due = LongStream.rangeClosed(1, 12).mapToObj(id -> new Board(id,
                id % 2 == 0 ? Source.WORKDAY : Source.GREENHOUSE, "t" + id, "Co", true, 720, null, null, null, 0, null,
                null, Instant.EPOCH, 0, null)).toList();
        AtomicInteger workdayNow = new AtomicInteger();
        AtomicInteger allNow = new AtomicInteger();
        AtomicInteger mostWorkday = new AtomicInteger();
        AtomicInteger mostAll = new AtomicInteger();

        List<BoardCheckResult> results = TickService.checkWithin(due, board -> {
            boolean workday = board.source() == Source.WORKDAY;
            mostAll.accumulateAndGet(allNow.incrementAndGet(), Math::max);
            if (workday) {
                mostWorkday.accumulateAndGet(workdayNow.incrementAndGet(), Math::max);
            }
            try {
                Thread.sleep(workday ? 40 : 10);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } finally {
                allNow.decrementAndGet();
                if (workday) {
                    workdayNow.decrementAndGet();
                }
            }
            return BoardCheckResult.notModified(board);
        }, System::nanoTime, System.nanoTime() + 60_000_000_000L);

        assertThat(results).hasSize(12).noneMatch(r -> r.outcome() == BoardCheckResult.Outcome.DEFERRED);
        assertThat(mostWorkday.get()).isEqualTo(1);
        assertThat(mostAll.get()).isBetween(2, TickService.MAX_CONCURRENT_BOARDS);
    }
}
