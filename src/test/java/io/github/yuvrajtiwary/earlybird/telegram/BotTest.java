package io.github.yuvrajtiwary.earlybird.telegram;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.github.yuvrajtiwary.earlybird.common.PrepLink;
import io.github.yuvrajtiwary.earlybird.common.RateLimiter;
import io.github.yuvrajtiwary.earlybird.persistence.AlertRepository;
import io.github.yuvrajtiwary.earlybird.persistence.User;
import io.github.yuvrajtiwary.earlybird.persistence.UserRepository;
import io.github.yuvrajtiwary.earlybird.profiles.ProfileService;
import io.github.yuvrajtiwary.earlybird.support.LogCapture;
import io.github.yuvrajtiwary.earlybird.telegram.api.Chat;
import io.github.yuvrajtiwary.earlybird.telegram.api.Message;
import io.github.yuvrajtiwary.earlybird.telegram.api.TelegramApi;
import io.github.yuvrajtiwary.earlybird.telegram.api.TelegramException;
import io.github.yuvrajtiwary.earlybird.telegram.api.TgUser;
import io.github.yuvrajtiwary.earlybird.telegram.api.Update;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import org.junit.jupiter.api.Test;

class BotTest {

    /** Telegram's user id, which is also the user's private chat id: never logged. */
    private static final long TELEGRAM_USER_ID = 987_654_321L;
    /** Our own {@code users.id}: what the logs name. */
    private static final long USER_ID = 5L;

    private final TelegramApi api = mock(TelegramApi.class);
    private final UserRepository users = mock(UserRepository.class);
    private final RateLimiter rateLimiter = mock(RateLimiter.class);
    private final Bot bot = new Bot(api, users, mock(AlertRepository.class), mock(SessionStore.class),
            mock(ProfileService.class), mock(ProfileFlows.class), mock(ResumeUpload.class), mock(AdminCommands.class),
            rateLimiter, Clock.systemUTC(), null, new Cards("https://eb.test"), mock(PrepLink.class));

    @Test
    void aUserWhoBlockedTheBotIsMarkedBlockedAndLoggedByOurIdOnly() {
        when(rateLimiter.tryAcquire(anyString(), any())).thenReturn(Duration.ZERO);
        when(users.findByTelegramUserId(TELEGRAM_USER_ID)).thenReturn(Optional.of(new User(USER_ID, TELEGRAM_USER_ID,
                TELEGRAM_USER_ID, "Asha", "asha", User.Status.ACTIVE, Instant.EPOCH, Instant.EPOCH, null)));
        when(api.sendMessage(anyLong(), anyString(), any()))
                .thenThrow(new TelegramException(403, "Forbidden: bot was blocked by the user", null));

        try (LogCapture logs = LogCapture.of(Bot.class)) {
            bot.handle(message("hello"));

            verify(users).updateStatus(USER_ID, User.Status.BLOCKED);
            assertThat(logs.lines()).containsExactly("User " + USER_ID + " has blocked the bot");
        }
    }

    private static Update message(String text) {
        TgUser from = new TgUser(TELEGRAM_USER_ID, false, "Asha", "asha");
        return new Update(1, new Message(1, from, new Chat(TELEGRAM_USER_ID, "private"), 1L, text, null), null);
    }
}
