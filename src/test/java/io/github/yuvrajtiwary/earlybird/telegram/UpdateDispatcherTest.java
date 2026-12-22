package io.github.yuvrajtiwary.earlybird.telegram;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.github.yuvrajtiwary.earlybird.persistence.TelegramUpdateRepository;
import io.github.yuvrajtiwary.earlybird.support.LogCapture;
import io.github.yuvrajtiwary.earlybird.telegram.api.Message;
import io.github.yuvrajtiwary.earlybird.telegram.api.TgUser;
import io.github.yuvrajtiwary.earlybird.telegram.api.Update;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DuplicateKeyException;

class UpdateDispatcherTest {

    private static final long USER_A = 1;
    private static final long USER_B = 2;
    private static final long TIMEOUT_SECONDS = 2;

    private final TelegramUpdateRepository repository = mock(TelegramUpdateRepository.class);
    private final Bot bot = mock(Bot.class);
    private UpdateDispatcher dispatcher;

    @BeforeEach
    void setUp() {
        when(repository.markReceived(anyLong())).thenReturn(true);
        dispatcher = new UpdateDispatcher(repository, bot);
    }

    @AfterEach
    void closeDispatcher() {
        dispatcher.close();
    }

    @RepeatedTest(20)
    void updatesFromOneUserAreHandledInOrder() throws Exception {
        Update first = update(1, USER_A);
        Update second = update(2, USER_A);
        CountDownLatch firstStarted = new CountDownLatch(1);
        CountDownLatch releaseFirst = new CountDownLatch(1);
        CountDownLatch secondStarted = new CountDownLatch(1);
        List<Long> handled = new CopyOnWriteArrayList<>();
        doAnswer(invocation -> {
            Update update = invocation.getArgument(0);
            handled.add(update.updateId());
            if (update.equals(first)) {
                firstStarted.countDown();
                assertThat(releaseFirst.await(TIMEOUT_SECONDS, TimeUnit.SECONDS)).isTrue();
            } else {
                secondStarted.countDown();
            }
            return null;
        }).when(bot).handle(any(Update.class));

        assertThat(dispatcher.dispatch(first)).isTrue();
        try {
            assertThat(firstStarted.await(TIMEOUT_SECONDS, TimeUnit.SECONDS)).isTrue();
            assertThat(dispatcher.dispatch(second)).isTrue();
            assertThat(secondStarted.await(100, TimeUnit.MILLISECONDS)).isFalse();
        } finally {
            releaseFirst.countDown();
        }

        assertThat(secondStarted.await(TIMEOUT_SECONDS, TimeUnit.SECONDS)).isTrue();
        assertThat(handled).containsExactly(first.updateId(), second.updateId());
    }

    @RepeatedTest(20)
    void differentUsersInDifferentLanesDoNotWaitForEachOther() throws Exception {
        assertThat(Math.floorMod(Long.hashCode(USER_A), UpdateDispatcher.LANES))
                .isNotEqualTo(Math.floorMod(Long.hashCode(USER_B), UpdateDispatcher.LANES));

        Update updateA = update(1, USER_A);
        Update updateB = update(2, USER_B);
        CountDownLatch userAStarted = new CountDownLatch(1);
        CountDownLatch releaseUserA = new CountDownLatch(1);
        CountDownLatch userBHandled = new CountDownLatch(1);
        doAnswer(invocation -> {
            Update update = invocation.getArgument(0);
            if (update.equals(updateA)) {
                userAStarted.countDown();
                assertThat(releaseUserA.await(TIMEOUT_SECONDS, TimeUnit.SECONDS)).isTrue();
            } else {
                userBHandled.countDown();
            }
            return null;
        }).when(bot).handle(any(Update.class));

        assertThat(dispatcher.dispatch(updateA)).isTrue();
        try {
            assertThat(userAStarted.await(TIMEOUT_SECONDS, TimeUnit.SECONDS)).isTrue();
            assertThat(dispatcher.dispatch(updateB)).isTrue();
            assertThat(userBHandled.await(TIMEOUT_SECONDS, TimeUnit.SECONDS)).isTrue();
        } finally {
            releaseUserA.countDown();
        }
    }

    @RepeatedTest(20)
    void aFullLaneRejectsFurtherUpdates() throws Exception {
        Update first = update(1, USER_A);
        CountDownLatch firstStarted = new CountDownLatch(1);
        CountDownLatch releaseFirst = new CountDownLatch(1);
        doAnswer(invocation -> {
            firstStarted.countDown();
            assertThat(releaseFirst.await(TIMEOUT_SECONDS, TimeUnit.SECONDS)).isTrue();
            return null;
        }).when(bot).handle(first);

        assertThat(dispatcher.dispatch(first)).isTrue();
        try {
            assertThat(firstStarted.await(TIMEOUT_SECONDS, TimeUnit.SECONDS)).isTrue();
            for (int i = 0; i < UpdateDispatcher.QUEUE_PER_LANE; i++) {
                assertThat(dispatcher.dispatch(update(i + 2, USER_A))).isTrue();
            }
            assertThat(dispatcher.dispatch(update(UpdateDispatcher.QUEUE_PER_LANE + 2L, USER_A))).isFalse();
        } finally {
            releaseFirst.countDown();
        }
    }

    @RepeatedTest(20)
    void duplicateUpdatesAreNotHandledByTheBot() throws Exception {
        Update duplicate = update(7, USER_A);
        CountDownLatch duplicateChecked = new CountDownLatch(1);
        when(repository.markReceived(duplicate.updateId())).thenAnswer(invocation -> {
            duplicateChecked.countDown();
            return false;
        });

        assertThat(dispatcher.dispatch(duplicate)).isTrue();

        assertThat(duplicateChecked.await(TIMEOUT_SECONDS, TimeUnit.SECONDS)).isTrue();
        verify(bot, never()).handle(any());
    }

    @RepeatedTest(20)
    void aBotFailureDoesNotStallTheLane() throws Exception {
        Update first = update(1, USER_A);
        Update next = update(2, USER_A);
        CountDownLatch firstStarted = new CountDownLatch(1);
        CountDownLatch nextHandled = new CountDownLatch(1);
        doAnswer(invocation -> {
            Update update = invocation.getArgument(0);
            if (update.equals(first)) {
                firstStarted.countDown();
                throw new IllegalStateException("expected test failure");
            }
            nextHandled.countDown();
            return null;
        }).when(bot).handle(any(Update.class));

        assertThat(dispatcher.dispatch(first)).isTrue();
        assertThat(firstStarted.await(TIMEOUT_SECONDS, TimeUnit.SECONDS)).isTrue();
        assertThat(dispatcher.dispatch(next)).isTrue();

        assertThat(nextHandled.await(TIMEOUT_SECONDS, TimeUnit.SECONDS)).isTrue();
        verify(bot).handle(next);
    }

    /**
     * A failure is logged by update id and exception class only: the Telegram user id is also the user's private chat
     * id, and a database error's message names the values it choked on.
     */
    @Test
    void aFailureIsLoggedWithoutTheUserIdOrTheExceptionMessage() {
        long telegramUserId = 987_654_321L;
        doAnswer(invocation -> {
            throw new DuplicateKeyException("duplicate key value violates unique constraint \"users_telegram_user_id_key\""
                    + " Detail: Key (telegram_user_id)=(" + telegramUserId + ") already exists.");
        }).when(bot).handle(any(Update.class));

        try (LogCapture logs = LogCapture.of(UpdateDispatcher.class)) {
            assertThat(dispatcher.dispatch(update(41, telegramUserId))).isTrue();

            await().atMost(Duration.ofSeconds(TIMEOUT_SECONDS)).until(() -> !logs.lines().isEmpty());
            assertThat(logs.lines()).containsExactly(
                    "Update 41 failed: org.springframework.dao.DuplicateKeyException");
        }
    }

    private static Update update(long updateId, long userId) {
        TgUser user = new TgUser(userId, false, "Test", "test");
        return new Update(updateId, new Message(updateId, user, null, null, null, null), null);
    }
}
