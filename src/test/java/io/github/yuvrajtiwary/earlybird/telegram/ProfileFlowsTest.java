package io.github.yuvrajtiwary.earlybird.telegram;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.github.yuvrajtiwary.earlybird.matching.RecentMatches;
import io.github.yuvrajtiwary.earlybird.persistence.Profile;
import io.github.yuvrajtiwary.earlybird.persistence.RoleCategory;
import io.github.yuvrajtiwary.earlybird.persistence.User;
import io.github.yuvrajtiwary.earlybird.persistence.UserRepository;
import io.github.yuvrajtiwary.earlybird.profiles.ProfileService;
import io.github.yuvrajtiwary.earlybird.telegram.Session.Draft;
import io.github.yuvrajtiwary.earlybird.telegram.Session.State;
import io.github.yuvrajtiwary.earlybird.telegram.api.CallbackQuery;
import io.github.yuvrajtiwary.earlybird.telegram.api.Chat;
import io.github.yuvrajtiwary.earlybird.telegram.api.Message;
import io.github.yuvrajtiwary.earlybird.telegram.api.TelegramApi;
import io.github.yuvrajtiwary.earlybird.telegram.api.TgUser;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;

class ProfileFlowsTest {

    private static final long CHAT = 77L;

    private final TelegramApi api = mock(TelegramApi.class);
    private final UserRepository users = mock(UserRepository.class);
    private final SessionStore sessions = mock(SessionStore.class);
    private final ProfileService profiles = mock(ProfileService.class);
    private final RecentMatches recentMatches = mock(RecentMatches.class);
    private final ProfileFlows flows = new ProfileFlows(api, users, sessions, profiles, Clock.systemUTC(),
            provider(recentMatches), new Cards("https://eb.test"), mock(NewUserGate.class));

    private final Profile profile = new Profile(5, List.of(RoleCategory.BACKEND), List.of("Bengaluru"), false, false,
            0.0, false, List.of("Java"), List.of(), null, 55, 10, null, null, Instant.EPOCH);

    @SuppressWarnings("unchecked")
    private static <T> ObjectProvider<T> provider(T bean) {
        ObjectProvider<T> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(bean);
        return provider;
    }

    /** An onboarded user, as {@code status} in the database; the returned copy says {@code seen}. */
    private User onboarded(User.Status seen, User.Status status) {
        when(users.findById(5)).thenReturn(Optional.of(user(status)));
        when(profiles.find(5)).thenReturn(Optional.of(profile));
        return user(seen);
    }

    private static User user(User.Status status) {
        return new User(5, 77, CHAT, "Asha", null, status, Instant.EPOCH, Instant.EPOCH, null);
    }

    private static CallbackQuery tap(String data) {
        return new CallbackQuery("cb1", new TgUser(77, false, "Asha", null),
                new Message(99, null, new Chat(CHAT, "private"), 1L, null, null), data);
    }

    /**
     * Issue #183: a paused user's recent matches would be skipped as inactive, and then never offered again, since a
     * job with an alert row isn't matched twice. The status is read again: the copy from before /pause says active.
     */
    @Test
    void recentMatchesWaitWhileAlertsArePaused() {
        User paused = onboarded(User.Status.ACTIVE, User.Status.PAUSED);
        when(sessions.load(5)).thenReturn(new Session(State.EDIT_ROLES,
                new Draft(List.of("backend", "mobile"), List.of(), null, null, null)));
        when(profiles.saveAnswers(eq(5L), any(), any(), anyDouble(), anyBoolean())).thenReturn(profile);

        assertThat(flows.onCallback(paused, tap("r:done"))).isEqualTo("Saved.");
        assertThat(flows.sendRecentMatches(paused)).isZero();

        verify(profiles).saveAnswers(eq(5L), eq(List.of(RoleCategory.BACKEND, RoleCategory.MOBILE)), any(),
                anyDouble(), anyBoolean());
        verify(recentMatches, never()).sendTo(anyLong());
    }

    /** Issue #183: /start once set up says whether alerts are on or paused, and changes neither. */
    @Test
    void startOnceSetUpSaysWhetherAlertsAreOnOrPaused() {
        when(sessions.load(5)).thenReturn(Session.idle());
        TgUser asha = new TgUser(77, false, "Asha", null);

        User paused = onboarded(User.Status.PAUSED, User.Status.PAUSED);
        when(users.findByTelegramUserId(77)).thenReturn(Optional.of(paused));
        flows.start(asha, CHAT);
        verify(api).sendMessage(eq(CHAT), eq(Texts.alertsPaused(profile)), isNull(), anyString());

        User active = onboarded(User.Status.ACTIVE, User.Status.ACTIVE);
        when(users.findByTelegramUserId(77)).thenReturn(Optional.of(active));
        flows.start(asha, CHAT);
        verify(api).sendMessage(eq(CHAT), eq(Texts.alertsOn(profile)), isNull(), anyString());

        verify(users, never()).updateStatus(anyLong(), any());
        verify(recentMatches, never()).sendTo(anyLong());
    }

    @Test
    void recentMatchesGoToAUserWhoseAlertsAreOn() {
        User active = onboarded(User.Status.ACTIVE, User.Status.ACTIVE);
        when(recentMatches.sendTo(5)).thenReturn(2);

        assertThat(flows.sendRecentMatches(active)).isEqualTo(2);
    }
}
