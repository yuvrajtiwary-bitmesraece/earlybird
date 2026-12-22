package io.github.yuvrajtiwary.earlybird.telegram;

import io.github.yuvrajtiwary.earlybird.matching.RecentMatches;
import io.github.yuvrajtiwary.earlybird.persistence.Profile;
import io.github.yuvrajtiwary.earlybird.persistence.RoleCategory;
import io.github.yuvrajtiwary.earlybird.persistence.User;
import io.github.yuvrajtiwary.earlybird.persistence.UserRepository;
import io.github.yuvrajtiwary.earlybird.profiles.LocationChoice;
import io.github.yuvrajtiwary.earlybird.profiles.ProfileService;
import io.github.yuvrajtiwary.earlybird.telegram.Session.Draft;
import io.github.yuvrajtiwary.earlybird.telegram.Session.State;
import io.github.yuvrajtiwary.earlybird.telegram.Cards.Card;
import io.github.yuvrajtiwary.earlybird.telegram.api.CallbackQuery;
import io.github.yuvrajtiwary.earlybird.telegram.api.InlineKeyboardMarkup;
import io.github.yuvrajtiwary.earlybird.telegram.api.Message;
import io.github.yuvrajtiwary.earlybird.telegram.api.TelegramApi;
import io.github.yuvrajtiwary.earlybird.telegram.api.TelegramException;
import io.github.yuvrajtiwary.earlybird.telegram.api.TgUser;
import java.time.Clock;
import java.util.List;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;

/**
 * Onboarding (spec 1.1: roles → locations → experience → internships → resume → summary) and the /prefs
 * editors, which reuse the same choices. State lives in {@link Session}, so a redeploy mid-way loses nothing.
 * The profile row is written after step 4, so the resume step (5) has somewhere to save skills; the user
 * becomes {@code active}, and alerts start, only when they finish.
 *
 * <p>Setup happens in one message (issue #45): /start sends the welcome card with one button, and each answer
 * edits that message into the next step, with « Back from step 2. Skipping the resume turns it into "all set".
 */
class ProfileFlows {

    private static final Logger log = LoggerFactory.getLogger(ProfileFlows.class);

    static final String STALE = "That menu is out of date.";

    private final TelegramApi api;
    private final UserRepository users;
    private final SessionStore sessions;
    private final ProfileService profiles;
    private final Clock clock;
    private final ObjectProvider<RecentMatches> recentMatches;
    private final Cards cards;
    private final NewUserGate newUsers;

    ProfileFlows(TelegramApi api, UserRepository users, SessionStore sessions, ProfileService profiles, Clock clock,
            ObjectProvider<RecentMatches> recentMatches, Cards cards, NewUserGate newUsers) {
        this.api = api;
        this.cards = cards;
        this.newUsers = newUsers;
        this.users = users;
        this.sessions = sessions;
        this.profiles = profiles;
        this.clock = clock;
        this.recentMatches = recentMatches;
    }

    static boolean onboarded(User user) {
        return user.consentAt() != null;
    }

    /**
     * After onboarding or a change that affects matching: up to 3 matches among open jobs from the last 30 days
     * (the matcher role; absent in a bot-only process). They arrive as normal alerts, labelled as recent.
     *
     * <p>Only while alerts are on (issue #183). For a paused user the Notifier skips each one as inactive, and a job
     * that already has an alert row is never matched again, so they'd be lost for good after /unpause. The status is
     * read again because the caller's copy may predate a /pause, or onboarding's switch to active.
     *
     * @return how many were sent (0 while alerts are off), or -1 in a process without the matcher role
     */
    int sendRecentMatches(User user) {
        RecentMatches r = recentMatches.getIfAvailable();
        if (r == null) {
            return -1;
        }
        boolean alertsOn = users.findById(user.id()).map(u -> u.status() == User.Status.ACTIVE).orElse(false);
        return alertsOn ? r.sendTo(user.id()) : 0;
    }

    /** /jobs: the user's best open matches right now (issue #14). Empty in a process without the matcher role. */
    List<RecentMatches.OpenMatch> openMatches(User user, int limit) {
        RecentMatches r = recentMatches.getIfAvailable();
        return r == null ? List.of() : r.best(user.id(), limit);
    }

    // ----------------------------------------------------------------------------------------- /start

    void start(TgUser from, long chatId) {
        Optional<User> existing = users.findByTelegramUserId(from.id());
        if (existing.isEmpty() && !newUsers.admit()) {
            // Issue #56: past the hourly ceiling a newcomer is asked back later; nothing is stored about them.
            log.info("A new user was asked to come back later: the hourly limit is reached");
            api.sendMessage(chatId, Texts.newUsersFull(), null);
            return;
        }
        User user = existing
                .orElseGet(() -> users.create(from.id(), chatId, from.firstName(), from.username(), clock.instant()));
        if (user.status() == User.Status.BLOCKED) {
            users.updateStatus(user.id(), onboarded(user) ? User.Status.ACTIVE : User.Status.ONBOARDING);
        }
        Session session = sessions.load(user.id());
        if (onboarded(user) && !session.state().onboarding()) {
            // Issue #183: /start doesn't switch paused alerts back on, so it mustn't say "Alerts are on".
            boolean paused = user.status() == User.Status.PAUSED;
            profiles.find(user.id()).ifPresent(p -> api.sendMessage(chatId,
                    paused ? Texts.alertsPaused(p) : Texts.alertsOn(p), null,
                    cards.url(paused ? Card.PREFS : Card.ALL_SET)));
            return;
        }
        if (!session.state().onboarding()) {
            // A new setup (issue #45): the welcome card with one button; the five steps follow in that message.
            Message welcome = api.sendMessage(chatId, Texts.welcome(from.firstName()), Keyboards.welcome(),
                    cards.url(Card.WELCOME));
            sessions.save(user.id(), new Session(State.ONBOARDING_ROLES, Draft.empty().withMessageId(welcome.messageId())));
            return;
        }
        // /start again half-way: the current step as a new message, which the rest of the setup continues in.
        Screen s = screen(session);
        Message step = api.sendMessage(chatId, s.text(), s.keyboard(), cards.url(s.card()));
        sessions.save(user.id(), session.with(session.draft().withMessageId(step.messageId())));
    }

    /** What a setup step shows: its text with the answers so far, its picker and its header card. */
    private record Screen(String text, InlineKeyboardMarkup keyboard, Card card) {}

    private static Screen screen(Session session) {
        Draft d = session.draft();
        return switch (session.state()) {
            case ONBOARDING_ROLES -> new Screen(Texts.stepRoles(), Keyboards.setupRoles(roles(d)), Card.ROLES);
            case ONBOARDING_LOCATIONS -> new Screen(Texts.stepLocations(roles(d)),
                    Keyboards.setupLocations(locations(d)), Card.LOCATIONS);
            case ONBOARDING_EXPERIENCE -> new Screen(Texts.stepExperience(roles(d), locations(d)),
                    Keyboards.setupExperience(), Card.EXPERIENCE);
            case ONBOARDING_INTERNSHIPS -> new Screen(Texts.stepInternships(roles(d), locations(d),
                    d.years() == null ? 0 : d.years()), Keyboards.setupInternships(), Card.INTERNSHIPS);
            case ONBOARDING_RESUME -> new Screen(Texts.stepResume(), Keyboards.setupResume(), Card.RESUME);
            default -> throw new IllegalStateException("not a setup step: " + session.state());
        };
    }

    /** Saves {@code next} and turns the tapped setup message into its step, in place. */
    private void moveTo(User user, long chatId, long messageId, Session next) {
        Session saved = next.with(next.draft().withMessageId(messageId));
        sessions.save(user.id(), saved);
        Screen s = screen(saved);
        api.editMessageText(chatId, messageId, s.text(), s.keyboard(), cards.url(s.card()));
    }

    // ----------------------------------------------------------------------------------------- buttons

    /** Handles go:, b:, r:, l:, x:, i:, cv:, p:, px:, pi:, s: and c: buttons. Returns a short toast, or null. */
    String onCallback(User user, CallbackQuery cq) {
        String data = cq.data();
        long chatId = cq.message().chat().id();
        long messageId = cq.message().messageId();
        Session session = sessions.load(user.id());
        String prefix = data.substring(0, data.indexOf(':'));
        String value = data.substring(data.indexOf(':') + 1);
        return switch (prefix) {
            case "go" -> setupTapped(user, session, chatId, messageId);
            case "b" -> backTapped(user, session, chatId, messageId);
            case "r" -> roleTapped(user, session, value, chatId, messageId);
            case "l" -> locationTapped(user, session, value, chatId, messageId);
            case "x" -> experienceTapped(user, session, value, chatId, messageId);
            case "i" -> internshipsTapped(user, session, "y".equals(value), chatId, messageId);
            case "cv" -> skipResumeTapped(user, session, chatId, messageId);
            case "p" -> prefsTapped(user, value, chatId, messageId);
            case "px" -> experienceChosen(user, value, chatId, messageId);
            case "pi" -> internshipsChosen(user, "y".equals(value), chatId, messageId);
            case "s" -> offered(value, Keyboards.MIN_SCORES)
                    .map(score -> profileChange(user, chatId, messageId, p -> profiles.setMinScore(user.id(), score)))
                    .orElse(STALE);
            case "c" -> offered(value, Keyboards.DAILY_CAPS)
                    .map(cap -> profileChange(user, chatId, messageId, p -> profiles.setDailyCap(user.id(), cap)))
                    .orElse(STALE);
            default -> STALE;
        };
    }

    /**
     * The tapped number, if the keyboard offers it. Callback data comes from the client and can be forged: "s:abc"
     * would throw, "c:500" break a database check, and "s:0" or "c:0" be saved. Anything else is treated as stale.
     */
    private static Optional<Integer> offered(String value, List<Integer> choices) {
        return choices.stream().filter(choice -> choice.toString().equals(value)).findFirst();
    }

    /** "Set up my alerts" on the welcome message: the current step takes its place. */
    private String setupTapped(User user, Session session, long chatId, long messageId) {
        if (!session.state().onboarding()) {
            return STALE;
        }
        moveTo(user, chatId, messageId, session);
        return null;
    }

    /** « Back: the previous step, with its answer still picked, so it can be changed. */
    private String backTapped(User user, Session session, long chatId, long messageId) {
        State previous = switch (session.state()) {
            case ONBOARDING_LOCATIONS -> State.ONBOARDING_ROLES;
            case ONBOARDING_EXPERIENCE -> State.ONBOARDING_LOCATIONS;
            case ONBOARDING_INTERNSHIPS -> State.ONBOARDING_EXPERIENCE;
            case ONBOARDING_RESUME -> State.ONBOARDING_INTERNSHIPS;
            default -> null;
        };
        if (previous == null) {
            return STALE;
        }
        moveTo(user, chatId, messageId, session.with(previous));
        return null;
    }

    private String roleTapped(User user, Session session, String value, long chatId, long messageId) {
        if (session.state() != State.ONBOARDING_ROLES && session.state() != State.EDIT_ROLES) {
            return STALE;
        }
        boolean setup = session.state() == State.ONBOARDING_ROLES;
        if (!value.equals("done")) {
            if (Labels.roleByCode(value).isEmpty()) {
                return STALE;
            }
            Session next = session.with(session.draft().toggleRole(value));
            sessions.save(user.id(), next);
            List<RoleCategory> picked = roles(next.draft());
            api.editMessageReplyMarkup(chatId, messageId, setup ? Keyboards.setupRoles(picked) : Keyboards.roles(picked));
            return null;
        }
        if (session.draft().roles().isEmpty()) {
            return "Pick at least one role.";
        }
        if (setup) {
            moveTo(user, chatId, messageId, session.with(State.ONBOARDING_LOCATIONS));
            return null;
        }
        Profile p = current(user);
        Profile saved = profiles.saveAnswers(user.id(), roles(session.draft()), ProfileService.locations(p),
                p.yearsExperience(), p.includeInternships());
        sessions.save(user.id(), Session.idle());
        api.editMessageText(chatId, messageId, Texts.prefs(saved), Keyboards.prefsMenu(), cards.url(Card.PREFS));
        sendRecentMatches(user);
        return "Saved.";
    }

    private String locationTapped(User user, Session session, String value, long chatId, long messageId) {
        if (session.state() != State.ONBOARDING_LOCATIONS && session.state() != State.EDIT_LOCATIONS) {
            return STALE;
        }
        boolean setup = session.state() == State.ONBOARDING_LOCATIONS;
        if (!value.equals("done")) {
            if (LocationChoice.byCode(value).isEmpty()) {
                return STALE;
            }
            Session next = session.with(session.draft().toggleLocation(value));
            sessions.save(user.id(), next);
            List<LocationChoice> picked = locations(next.draft());
            api.editMessageReplyMarkup(chatId, messageId,
                    setup ? Keyboards.setupLocations(picked) : Keyboards.locations(picked));
            return null;
        }
        if (session.draft().locations().isEmpty()) {
            return "Pick at least one location.";
        }
        if (setup) {
            moveTo(user, chatId, messageId, session.with(State.ONBOARDING_EXPERIENCE));
            return null;
        }
        Profile p = current(user);
        Profile saved = profiles.saveAnswers(user.id(), p.roles(), locations(session.draft()), p.yearsExperience(),
                p.includeInternships());
        sessions.save(user.id(), Session.idle());
        api.editMessageText(chatId, messageId, Texts.prefs(saved), Keyboards.prefsMenu(), cards.url(Card.PREFS));
        sendRecentMatches(user);
        return "Saved.";
    }

    /**
     * Setup's experience step ({@code x:}). Issue #183: only during that step. /prefs used to send the same data, so
     * an old setup message's button, tapped days later, changed the saved experience; /prefs now sends {@code px:}.
     */
    private String experienceTapped(User user, Session session, String code, long chatId, long messageId) {
        Optional<Labels.Experience> choice = Labels.experienceByCode(code);
        if (choice.isEmpty() || session.state() != State.ONBOARDING_EXPERIENCE) {
            return STALE;
        }
        double years = choice.get().years();
        moveTo(user, chatId, messageId, new Session(State.ONBOARDING_INTERNSHIPS, session.draft().withYears(years)));
        return null;
    }

    /** Setup's internships step ({@code i:}), and only then, as for {@link #experienceTapped}. */
    private String internshipsTapped(User user, Session session, boolean include, long chatId, long messageId) {
        if (session.state() != State.ONBOARDING_INTERNSHIPS) {
            return STALE;
        }
        Draft d = session.draft().withInternships(include);
        // Save the answers now, so the resume step has a profile to add skills to.
        profiles.saveAnswers(user.id(), roles(d), locations(d), d.years() == null ? 0 : d.years(), include);
        moveTo(user, chatId, messageId, new Session(State.ONBOARDING_RESUME, d));
        return null;
    }

    private String skipResumeTapped(User user, Session session, long chatId, long messageId) {
        if (session.state() == State.ONBOARDING_RESUME) {
            allSet(user, chatId, messageId); // the setup message itself becomes "You're all set"
            return null;
        }
        if (session.state() == State.AWAITING_RESUME) {
            sessions.save(user.id(), Session.idle());
            api.editMessageText(chatId, messageId, Texts.uploadCancelled(), null);
            return null;
        }
        return STALE;
    }

    // ----------------------------------------------------------------------------------------- /prefs

    void showPrefs(User user, long chatId) {
        profiles.find(user.id()).ifPresent(p -> api.sendMessage(chatId, Texts.prefs(p), Keyboards.prefsMenu(), cards.url(Card.PREFS)));
    }

    private String prefsTapped(User user, String item, long chatId, long messageId) {
        if (!onboarded(user)) {
            return STALE;
        }
        Profile p = current(user);
        switch (item) {
            case "roles" -> {
                List<String> codes = p.roles().stream().map(Labels::code).toList();
                sessions.save(user.id(), new Session(State.EDIT_ROLES, new Draft(codes, List.of(), null, null, null)));
                api.editMessageText(chatId, messageId, Texts.editRoles(), Keyboards.roles(p.roles()), cards.url(Card.PREFS));
            }
            case "locs" -> {
                List<LocationChoice> current = ProfileService.locations(p);
                List<String> codes = current.stream().map(LocationChoice::code).toList();
                sessions.save(user.id(), new Session(State.EDIT_LOCATIONS, new Draft(List.of(), codes, null, null, null)));
                api.editMessageText(chatId, messageId, Texts.editLocations(), Keyboards.locations(current), cards.url(Card.PREFS));
            }
            case "exp" -> api.editMessageText(chatId, messageId, Texts.editExperience(), Keyboards.experience(), cards.url(Card.PREFS));
            case "intern" -> api.editMessageText(chatId, messageId, Texts.editInternships(), Keyboards.internships(), cards.url(Card.PREFS));
            case "score" -> api.editMessageText(chatId, messageId, Texts.minScorePrompt(), Keyboards.minScore(p.minScore()), cards.url(Card.PREFS));
            case "cap" -> api.editMessageText(chatId, messageId, Texts.dailyCapPrompt(), Keyboards.dailyCap(p.dailyCap()), cards.url(Card.PREFS));
            case "back" -> api.editMessageText(chatId, messageId, Texts.prefs(p), Keyboards.prefsMenu(), cards.url(Card.PREFS));
            default -> {
                return STALE;
            }
        }
        return null;
    }

    /**
     * /prefs → Experience ({@code px:}). A picker sent before issue #183 carries setup's {@code x:} instead; it now
     * answers "out of date", since nothing tells it apart from an old setup message, and /prefs gives a new one.
     */
    private String experienceChosen(User user, String code, long chatId, long messageId) {
        Optional<Labels.Experience> choice = Labels.experienceByCode(code);
        if (choice.isEmpty()) {
            return STALE;
        }
        double years = choice.get().years();
        return matchingChange(user, chatId, messageId, p -> profiles.saveAnswers(user.id(), p.roles(),
                ProfileService.locations(p), years, p.includeInternships()));
    }

    /** /prefs → Internships ({@code pi:}), as for {@link #experienceChosen}. */
    private String internshipsChosen(User user, boolean include, long chatId, long messageId) {
        return matchingChange(user, chatId, messageId, p -> profiles.saveAnswers(user.id(), p.roles(),
                ProfileService.locations(p), p.yearsExperience(), include));
    }

    /** A change that can bring new matches: it's saved, then the recent ones go out. */
    private String matchingChange(User user, long chatId, long messageId,
            java.util.function.Function<Profile, Profile> change) {
        String toast = profileChange(user, chatId, messageId, change);
        if (!STALE.equals(toast)) {
            sendRecentMatches(user);
        }
        return toast;
    }

    private String profileChange(User user, long chatId, long messageId, java.util.function.Function<Profile, Profile> change) {
        if (!onboarded(user)) {
            return STALE;
        }
        Profile saved = change.apply(current(user));
        sessions.save(user.id(), Session.idle());
        api.editMessageText(chatId, messageId, Texts.prefs(saved), Keyboards.prefsMenu(), cards.url(Card.PREFS));
        return "Saved.";
    }

    // ----------------------------------------------------------------------------------------- finish

    /**
     * Setup finished with a resume (sent while {@code setup} was at step 5). The setup message keeps its step
     * header without the buttons, which would only be out of date now, and "all set" follows below the result.
     */
    void finish(User user, long chatId, Session setup) {
        Long setupMessage = setup.draft().messageId();
        if (setupMessage != null) {
            try {
                api.editMessageText(chatId, setupMessage, done(Texts.stepResume(), "Sent"), null);
            } catch (TelegramException e) {
                log.debug("Could not tidy the setup message: {}", e.getMessage()); // cosmetic; carry on
            }
        }
        allSet(user, chatId, null);
    }

    /**
     * Alerts on. The all-set message (an edit of {@code messageId}, or a new message if null) goes out first, then
     * the open jobs that already match are sent, then the message says how many are coming, so none of those
     * alerts can arrive above it.
     */
    private void allSet(User user, long chatId, Long messageId) {
        users.activate(user.id(), clock.instant());
        sessions.save(user.id(), Session.idle());
        Optional<Profile> profile = profiles.find(user.id());
        if (profile.isEmpty()) {
            return; // can't happen: the answers are saved at step 4
        }
        String card = cards.url(Card.ALL_SET);
        Long shown = null;
        if (messageId != null) {
            try {
                api.editMessageText(chatId, messageId, Texts.alertsOn(profile.get()), null, card);
                shown = messageId;
            } catch (TelegramException e) {
                log.debug("Could not edit the setup message, sending all-set instead: {}", e.getMessage());
            }
        }
        if (shown == null) {
            shown = api.sendMessage(chatId, Texts.alertsOn(profile.get()), null, card).messageId();
        }
        int open = sendRecentMatches(user);
        if (open >= 0) {
            try {
                api.editMessageText(chatId, shown, Texts.alertsOn(profile.get(), open), null, card);
            } catch (TelegramException e) {
                log.debug("Could not add the open-match count: {}", e.getMessage()); // cosmetic; carry on
            }
        }
    }

    private Profile current(User user) {
        return profiles.find(user.id()).orElseThrow(() -> new IllegalStateException("onboarded user without profile"));
    }

    /** The step, now answered: its headline, then "✓ <answer>", with the buttons removed. */
    private static String done(String question, String answer) {
        return question.split("\n")[0] + "\n✓ " + io.github.yuvrajtiwary.earlybird.common.Html.escape(answer);
    }

    private static List<RoleCategory> roles(Draft d) {
        return d.roles().stream().flatMap(code -> Labels.roleByCode(code).stream()).toList();
    }

    private static List<LocationChoice> locations(Draft d) {
        return d.locations().stream().flatMap(code -> LocationChoice.byCode(code).stream()).toList();
    }
}
