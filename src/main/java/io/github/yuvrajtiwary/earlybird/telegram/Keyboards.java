package io.github.yuvrajtiwary.earlybird.telegram;

import static io.github.yuvrajtiwary.earlybird.telegram.api.InlineKeyboardButton.callback;

import io.github.yuvrajtiwary.earlybird.persistence.RoleCategory;
import io.github.yuvrajtiwary.earlybird.profiles.LocationChoice;
import io.github.yuvrajtiwary.earlybird.telegram.api.InlineKeyboardButton;
import io.github.yuvrajtiwary.earlybird.telegram.api.InlineKeyboardMarkup;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;

/**
 * The inline keyboards. Callback data (sent back when a button is tapped) must fit in 64 bytes, so it is a
 * short prefix plus a code, e.g. {@code r:backend} or {@code l:blr}. A test checks every button's size.
 *
 * <ul>
 *   <li>{@code go:setup} start the setup steps, {@code b:back} the previous setup step
 *   <li>{@code r:} toggle role, {@code l:} toggle location ({@code :done} for Next or Done)
 *   <li>{@code x:} experience, {@code i:} internships (setup), {@code cv:skip} skip the resume
 *   <li>{@code p:} preferences menu, {@code px:} experience, {@code pi:} internships (/prefs), {@code s:} min score,
 *       {@code c:} daily cap, {@code del:} delete confirm
 * </ul>
 *
 * <p>Setup (issue #45) happens in one message, so its pickers carry « Back and Next ➜. The /prefs editors reuse
 * the same choices with Done. Experience and internships save on the tap, so the /prefs ones have prefixes of
 * their own (issue #183): an old setup message's button must change nothing.
 */
final class Keyboards {

    static final String CHECK = "✓ ";
    static final String BACK = "b:back";
    /** The alert thresholds {@code s:} offers; a tap with any other value is refused. */
    static final List<Integer> MIN_SCORES = List.of(40, 50, 55, 60, 70, 80);
    /** The daily caps {@code c:} offers; a tap with any other value is refused. */
    static final List<Integer> DAILY_CAPS = List.of(3, 5, 10, 20);

    private Keyboards() {}

    // ------------------------------------------------------------------------------------ setup

    /** The welcome message's one button; the steps then follow in that same message. */
    static InlineKeyboardMarkup welcome() {
        return new InlineKeyboardMarkup(List.of(List.of(callback("Set up my alerts ➜", "go:setup"))));
    }

    static InlineKeyboardMarkup setupRoles(Collection<RoleCategory> selected) {
        return withNav(twoPerRow(roleButtons(selected)), false, "r:done");
    }

    static InlineKeyboardMarkup setupLocations(Collection<LocationChoice> selected) {
        return withNav(twoPerRow(locationButtons(selected)), true, "l:done");
    }

    static InlineKeyboardMarkup setupExperience() {
        return withNav(twoPerRow(experienceButtons("x:")), true, null);
    }

    static InlineKeyboardMarkup setupInternships() {
        return withNav(List.of(internshipButtons("i:")), true, null);
    }

    static InlineKeyboardMarkup setupResume() {
        return new InlineKeyboardMarkup(List.of(List.of(callback("« Back", BACK), callback("Skip for now", "cv:skip"))));
    }

    // ------------------------------------------------------------------------------------ /prefs editors

    static InlineKeyboardMarkup roles(Collection<RoleCategory> selected) {
        return withDone(twoPerRow(roleButtons(selected)), "r:done");
    }

    static InlineKeyboardMarkup locations(Collection<LocationChoice> selected) {
        return withDone(twoPerRow(locationButtons(selected)), "l:done");
    }

    static InlineKeyboardMarkup experience() {
        return new InlineKeyboardMarkup(twoPerRow(experienceButtons("px:")));
    }

    static InlineKeyboardMarkup internships() {
        return new InlineKeyboardMarkup(List.of(internshipButtons("pi:")));
    }

    private static List<InlineKeyboardButton> roleButtons(Collection<RoleCategory> selected) {
        List<InlineKeyboardButton> buttons = new ArrayList<>();
        for (RoleCategory role : Labels.ROLES) {
            buttons.add(callback((selected.contains(role) ? CHECK : "") + Labels.role(role), "r:" + Labels.code(role)));
        }
        return buttons;
    }

    private static List<InlineKeyboardButton> locationButtons(Collection<LocationChoice> selected) {
        List<InlineKeyboardButton> buttons = new ArrayList<>();
        for (LocationChoice location : LocationChoice.values()) {
            buttons.add(callback((selected.contains(location) ? CHECK : "") + location.label(), "l:" + location.code()));
        }
        return buttons;
    }

    private static List<InlineKeyboardButton> experienceButtons(String prefix) {
        List<InlineKeyboardButton> buttons = new ArrayList<>();
        for (Labels.Experience e : Labels.EXPERIENCE) {
            buttons.add(callback(e.label(), prefix + e.code()));
        }
        return buttons;
    }

    private static List<InlineKeyboardButton> internshipButtons(String prefix) {
        return List.of(callback("Yes, include them", prefix + "y"), callback("Full-time only", prefix + "n"));
    }

    static InlineKeyboardMarkup cancelUpload() {
        return new InlineKeyboardMarkup(List.of(List.of(callback("Cancel", "cv:skip"))));
    }

    static InlineKeyboardMarkup prefsMenu() {
        return new InlineKeyboardMarkup(List.of(
                List.of(callback("Roles", "p:roles"), callback("Locations", "p:locs")),
                List.of(callback("Experience", "p:exp"), callback("Internships", "p:intern")),
                List.of(callback("Alert threshold", "p:score"), callback("Daily cap", "p:cap"))));
    }

    static InlineKeyboardMarkup minScore(int current) {
        List<InlineKeyboardButton> buttons = new ArrayList<>();
        for (int score : MIN_SCORES) {
            buttons.add(callback((score == current ? CHECK : "") + score, "s:" + score));
        }
        return withBack(List.of(buttons.subList(0, 3), buttons.subList(3, 6)));
    }

    static InlineKeyboardMarkup dailyCap(int current) {
        List<InlineKeyboardButton> buttons = new ArrayList<>();
        for (int cap : DAILY_CAPS) {
            buttons.add(callback((cap == current ? CHECK : "") + cap, "c:" + cap));
        }
        return withBack(List.of(buttons));
    }

    static InlineKeyboardMarkup confirmDelete() {
        return new InlineKeyboardMarkup(List.of(List.of(
                callback("Delete everything", "del:yes"), callback("Keep my data", "del:no"))));
    }

    /** Every keyboard the bot can show; the callback-size test walks these. */
    static List<InlineKeyboardMarkup> all() {
        return List.of(welcome(), setupRoles(Labels.ROLES), setupLocations(List.of(LocationChoice.values())),
                setupExperience(), setupInternships(), setupResume(), roles(Labels.ROLES),
                locations(List.of(LocationChoice.values())), experience(), internships(), cancelUpload(), prefsMenu(),
                minScore(55), dailyCap(10), confirmDelete());
    }

    private static List<List<InlineKeyboardButton>> twoPerRow(List<InlineKeyboardButton> buttons) {
        List<List<InlineKeyboardButton>> rows = new ArrayList<>();
        for (int i = 0; i < buttons.size(); i += 2) {
            rows.add(buttons.subList(i, Math.min(i + 2, buttons.size())));
        }
        return rows;
    }

    private static InlineKeyboardMarkup withDone(List<List<InlineKeyboardButton>> rows, String doneData) {
        List<List<InlineKeyboardButton>> all = new ArrayList<>(rows);
        all.add(List.of(callback("Done ➜", doneData)));
        return new InlineKeyboardMarkup(all);
    }

    /** A setup step's last row: « Back (from step 2 on), and Next ➜ for the pick-several steps. */
    private static InlineKeyboardMarkup withNav(List<List<InlineKeyboardButton>> rows, boolean back, String nextData) {
        List<InlineKeyboardButton> nav = new ArrayList<>();
        if (back) {
            nav.add(callback("« Back", BACK));
        }
        if (nextData != null) {
            nav.add(callback("Next ➜", nextData));
        }
        List<List<InlineKeyboardButton>> all = new ArrayList<>(rows);
        all.add(nav);
        return new InlineKeyboardMarkup(all);
    }

    private static InlineKeyboardMarkup withBack(List<List<InlineKeyboardButton>> rows) {
        List<List<InlineKeyboardButton>> all = new ArrayList<>(rows);
        all.add(List.of(callback("« Back", "p:back")));
        return new InlineKeyboardMarkup(all);
    }
}
