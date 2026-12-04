package io.github.yuvrajtiwary.earlybird.telegram;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.yuvrajtiwary.earlybird.persistence.RoleCategory;
import io.github.yuvrajtiwary.earlybird.profiles.LocationChoice;
import io.github.yuvrajtiwary.earlybird.telegram.api.InlineKeyboardButton;
import io.github.yuvrajtiwary.earlybird.telegram.api.InlineKeyboardMarkup;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.junit.jupiter.api.Test;

class KeyboardsTest {

    private static List<InlineKeyboardButton> buttons(InlineKeyboardMarkup keyboard) {
        return keyboard.inlineKeyboard().stream().flatMap(List::stream).toList();
    }

    @Test
    void everyButtonsCallbackDataFitsTelegramsLimit() {
        for (InlineKeyboardMarkup keyboard : Keyboards.all()) {
            for (InlineKeyboardButton button : buttons(keyboard)) {
                assertThat(button.callbackData().getBytes(StandardCharsets.UTF_8))
                        .as(button.text()).hasSizeLessThanOrEqualTo(64);
            }
        }
    }

    @Test
    void selectedChoicesAreTicked() {
        var roles = buttons(Keyboards.roles(List.of(RoleCategory.BACKEND)));
        assertThat(roles).filteredOn(b -> b.callbackData().equals("r:backend"))
                .singleElement().extracting(InlineKeyboardButton::text).isEqualTo("✓ Backend");
        assertThat(roles).filteredOn(b -> b.callbackData().equals("r:frontend"))
                .singleElement().extracting(InlineKeyboardButton::text).isEqualTo("Frontend");
        assertThat(roles).extracting(InlineKeyboardButton::callbackData).contains("r:done").doesNotContain("r:other");

        var locations = buttons(Keyboards.locations(List.of(LocationChoice.REMOTE_INDIA)));
        assertThat(locations).filteredOn(b -> b.callbackData().equals("l:rin"))
                .singleElement().extracting(InlineKeyboardButton::text).isEqualTo("✓ Remote (India)");
    }

    /** Issue #45: setup happens in one message, so its steps carry « Back (from step 2) and Next. */
    @Test
    void setupStepsCanGoBackAndForward() {
        assertThat(buttons(Keyboards.welcome())).extracting(InlineKeyboardButton::callbackData).containsExactly("go:setup");
        assertThat(lastRow(Keyboards.setupRoles(List.of()))).containsExactly("r:done");
        assertThat(lastRow(Keyboards.setupLocations(List.of()))).containsExactly(Keyboards.BACK, "l:done");
        assertThat(lastRow(Keyboards.setupExperience())).containsExactly(Keyboards.BACK);
        assertThat(lastRow(Keyboards.setupInternships())).containsExactly(Keyboards.BACK);
        assertThat(lastRow(Keyboards.setupResume())).containsExactly(Keyboards.BACK, "cv:skip");
        assertThat(buttons(Keyboards.setupRoles(List.of(RoleCategory.MOBILE))))
                .filteredOn(b -> b.callbackData().equals("r:mobile"))
                .singleElement().extracting(InlineKeyboardButton::text).isEqualTo("✓ Mobile");
        // The /prefs editors keep Done and have no Back.
        assertThat(lastRow(Keyboards.roles(List.of()))).containsExactly("r:done");
        assertThat(buttons(Keyboards.experience())).extracting(InlineKeyboardButton::callbackData)
                .doesNotContain(Keyboards.BACK);
    }

    private static List<String> lastRow(InlineKeyboardMarkup keyboard) {
        return keyboard.inlineKeyboard().getLast().stream().map(InlineKeyboardButton::callbackData).toList();
    }

    @Test
    void offersExactlyTheSpecsChoices() {
        assertThat(buttons(Keyboards.roles(List.of()))).hasSize(13 + 1);             // 13 roles (issue #174) + Done
        assertThat(buttons(Keyboards.locations(List.of()))).hasSize(10 + 1);         // 8 cities, 2 remote + Done
        assertThat(buttons(Keyboards.setupExperience())).extracting(InlineKeyboardButton::callbackData)
                .containsExactly("x:0", "x:0.5", "x:1.5", "x:2.5", "x:4", "x:6.5", "x:10", // issue #188: 3 more
                        Keyboards.BACK);
    }

    /** Issue #183: an old setup message's experience or internships button must not change /prefs. */
    @Test
    void thePrefsPickersHavePrefixesOfTheirOwn() {
        assertThat(buttons(Keyboards.experience())).extracting(InlineKeyboardButton::callbackData)
                .containsExactly("px:0", "px:0.5", "px:1.5", "px:2.5", "px:4", "px:6.5", "px:10");
        assertThat(buttons(Keyboards.internships())).extracting(InlineKeyboardButton::callbackData)
                .containsExactly("pi:y", "pi:n");
        assertThat(buttons(Keyboards.setupInternships())).extracting(InlineKeyboardButton::callbackData)
                .containsExactly("i:y", "i:n", Keyboards.BACK);
    }
}
