package io.github.yuvrajtiwary.earlybird.telegram;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.yuvrajtiwary.earlybird.matching.RecentMatches;
import io.github.yuvrajtiwary.earlybird.persistence.AlertRepository.UserStats;
import io.github.yuvrajtiwary.earlybird.persistence.Profile;
import io.github.yuvrajtiwary.earlybird.persistence.RoleCategory;
import io.github.yuvrajtiwary.earlybird.profiles.ResumeFacts;
import io.github.yuvrajtiwary.earlybird.support.HtmlBalance;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;

class TextsTest {

    private static Profile profile(List<String> skills) {
        return new Profile(1, List.of(RoleCategory.BACKEND, RoleCategory.FULLSTACK), List.of("Bengaluru"), true, false,
                0.5, true, skills, List.of(), 2025, 55, 10, null, null, Instant.EPOCH);
    }

    @Test
    void userSuppliedTextIsEscaped() {
        assertThat(Texts.welcome("<script>")).contains("&lt;script&gt;").doesNotContain("<script>");
        assertThat(Texts.skills(List.of("C#", "R&D <tools>"))).contains("R&amp;D &lt;tools&gt;");
    }

    @Test
    void theSummaryShowsEveryAnswer() {
        String text = Texts.alertsOn(profile(List.of("Java", "Spring Boot")));

        assertThat(text).contains("Alerts are on", "Backend, Full-stack", "Bengaluru, Remote (India)",
                "Under 1 year", "included", "Java, Spring Boot");
    }

    /** Issue #183: /start doesn't switch paused alerts back on, so it says they're paused and how to resume them. */
    @Test
    void theSummaryForAPausedUserSaysSo() {
        String text = Texts.alertsPaused(profile(List.of("Java")));

        assertThat(text).contains("Alerts are paused", "/unpause", "Backend, Full-stack", "Java")
                .doesNotContain("Alerts are on", "within minutes");
    }

    @Test
    void noSkillsYetSuggestsUploadingAResume() {
        assertThat(Texts.alertsOn(profile(List.of()))).contains("/upload");
        assertThat(Texts.alertsOn(profile(List.of()))).containsOnlyOnce("Fledgling");
    }

    @Test
    void theConsentTextIsShownBeforeEveryUpload() {
        String consent = "sent to Google's Gemini API";
        assertThat(Texts.stepResume()).contains(consent, "email, phone and links removed", "isn't stored");
        assertThat(Texts.uploadPrompt()).contains(consent);
    }

    @Test
    void resumeResultMentionsAMismatchWithTheChosenExperience() {
        var facts = new ResumeFacts(List.of("Java"), 2.5, 2023, List.of());

        assertThat(Texts.resumeRead(facts, 0.0)).contains("about 2.5 years", "/prefs");
        assertThat(Texts.resumeRead(facts, 2.5)).doesNotContain("/prefs");
    }

    @Test
    void statsWithAndWithoutAlerts() {
        assertThat(Texts.stats(new UserStats(0, 0, 0, 0, 0, 0, null))).contains("No alerts yet");
        assertThat(Texts.stats(new UserStats(12, 9, 3, 11, 8, 2, "Kafka")))
                .contains("12 alerts: 9 instant, 3 in digests", "8 of 10 rated relevant", "Most-missed skill: Kafka");
    }

    @Test
    void experienceLabelsPickTheNearestOption() {
        assertThat(Labels.experience(0)).isEqualTo("Student / fresher");
        assertThat(Labels.experience(1.3)).isEqualTo("1–2 years");
        assertThat(Labels.experience(2.9)).isEqualTo("2–3 years");
        assertThat(Labels.experience(9)).isEqualTo("8+ years"); // issue #188: experienced people too
        assertThat(Labels.experience(20)).isEqualTo("8+ years");
    }

    private static final Instant NOW = Instant.parse("2026-11-29T12:00:00Z");

    private static RecentMatches.OpenMatch openMatch(String title, String company, String url, Instant postedAt) {
        return new RecentMatches.OpenMatch(title, company, url, List.of("Bengaluru"), "Bengaluru, India", "hybrid", 72, postedAt);
    }

    /** Issue #14: /jobs lists each match with a direct link, its place, score and age (when known). */
    @Test
    void jobsListsEachMatchWithItsDirectLink() {
        String text = Texts.jobs(List.of(
                openMatch("Software Engineer I", "AiPrise", "https://jobs.ashbyhq.com/aiprise/1", NOW.minus(Duration.ofDays(3))),
                openMatch("Associate Engineer", "Brillio", "https://jobs.lever.co/brillio-2/2", null)), NOW);

        assertThat(text).isEqualTo("""
                <b>Your best open matches</b>
                2 open jobs from the last 30 days, best first.

                <b><a href="https://jobs.ashbyhq.com/aiprise/1">Software Engineer I</a></b>
                AiPrise · Bengaluru · Hybrid
                72% match · posted 3 days ago

                <b><a href="https://jobs.lever.co/brillio-2/2">Associate Engineer</a></b>
                Brillio · Bengaluru · Hybrid
                72% match

                <i>New jobs still reach you as alerts the moment they go live.</i>""");
    }

    /** Issue #102: with a prep link, each match offers a mock interview for that job, as the alert button does. */
    @Test
    void jobsOfferAMockInterviewForEachMatch() {
        var prep = new io.github.yuvrajtiwary.earlybird.common.PrepLink(
                "https://prep.example/new?role={title}&company={company}&skills={skills}");
        String text = Texts.jobs(List.of(
                openMatch("SDE I", "R&D Labs", "https://jobs.example/1", NOW.minus(Duration.ofDays(1))),
                openMatch("Data Engineer", "Acme", "https://jobs.example/2", null)), NOW, prep);

        assertThat(text).contains("72% match · posted 24 h ago · <a href=\"https://prep.example/new?role=SDE+I"
                        + "&amp;company=R%26D+Labs&amp;skills=\">Mock interview ↗</a>\n",
                "72% match · <a href=\"https://prep.example/new?role=Data+Engineer&amp;company=Acme&amp;skills=\">"
                        + "Mock interview ↗</a>\n");
        assertThat(HtmlBalance.unbalanced(text)).isEmpty();
        assertThat(Texts.jobs(List.of(), NOW, prep)).doesNotContain("Mock interview");
    }

    @Test
    void jobsWithNothingOpenSuggestsWideningTheSearch() {
        assertThat(Texts.jobs(List.of(), NOW)).contains("Nothing open matches", "/prefs");
        assertThat(Texts.help()).contains("/jobs");
        // Issue #96: Fledgling, the mock-interview sibling, is mentioned once in /help and once when alerts go on.
        assertThat(Texts.help()).contains("<a href=\"" + Texts.FLEDGLING + "\">Fledgling</a>")
                .doesNotEndWith("\n");
        assertThat(Commands.MENU).extracting(c -> c.command()).contains("jobs");
    }

    /** Issue #47: each step's card asks the question, so the text says only what to do. */
    @Test
    void onboardingStepsShowTheirProgress() {
        assertThat(Texts.stepRoles()).isEqualTo("<b>Roles</b> · step 1 of 5\nPick all that fit, then tap Next.");
        assertThat(Texts.stepInternships(List.of(), List.of(), 0)).startsWith("<b>Internships</b> · step 4 of 5");
        assertThat(Texts.stepResume()).startsWith("<b>Resume</b> · step 5 of 5").contains("paperclip");
        assertThat(List.of(Texts.stepRoles(), Texts.stepLocations(List.of()), Texts.stepExperience(List.of(), List.of())))
                .noneMatch(t -> t.contains("Which kinds of roles") || t.contains("Where can you work")
                        || t.contains("How much full-time"));
    }

    /** Issue #45: the setup message changes in place, so each step shows the answers given so far. */
    @Test
    void laterStepsShowTheAnswersSoFar() {
        var roles = List.of(RoleCategory.BACKEND, RoleCategory.DATA_SCIENCE_ML);
        var places = List.of(io.github.yuvrajtiwary.earlybird.profiles.LocationChoice.PUNE,
                io.github.yuvrajtiwary.earlybird.profiles.LocationChoice.REMOTE_INDIA);

        assertThat(Texts.stepLocations(roles)).endsWith("<i>Roles: Backend, Data science / ML</i>");
        assertThat(Texts.stepExperience(roles, places))
                .endsWith("<i>Roles: Backend, Data science / ML\nLocations: Pune, Remote (India)</i>");
        assertThat(Texts.stepInternships(roles, places, 1.5)).endsWith("\nExperience: 1–2 years</i>");
    }

    /** Issue #45: "all set" says whether open jobs that already match are on their way. */
    @Test
    void allSetSaysWhatComesNext() {
        Profile p = profile(List.of("Java"));

        assertThat(Texts.alertsOn(p, 3)).contains("<b>3 open jobs already match you.</b> They're coming up next.");
        assertThat(Texts.alertsOn(p, 1)).contains("<b>One open job already matches you.</b> It's coming up next.");
        assertThat(Texts.alertsOn(p, 0)).contains("Nothing open matches you right now");
        assertThat(Texts.alertsOn(p)).doesNotContain("open job", "Nothing open").contains("/jobs");
    }

    @Test
    void longSkillListsAreShortenedOnTheProfileCardOnly() {
        List<String> many = java.util.stream.IntStream.rangeClosed(1, 20).mapToObj(i -> "Skill" + i).toList();

        assertThat(Texts.alertsOn(profile(many))).contains("Skill10 +10 more").doesNotContain("Skill11");
        assertThat(Texts.skills(many)).contains("Skill20").doesNotContain("more");
        assertThat(Texts.skillList(List.of("A", "B"), 1)).isEqualTo("A +1 more");
    }

    /** Telegram rejects a whole message over one unbalanced tag, so every text is checked, filled in fully. */
    @Test
    void everyMessageIsWellFormedHtmlWithinTelegramsLimit() {
        var facts = new ResumeFacts(List.of("Java", "R&D"), 2.5, 2023, List.of());
        var roles = List.of(RoleCategory.QA_TEST);
        var places = List.of(io.github.yuvrajtiwary.earlybird.profiles.LocationChoice.DELHI_NCR);
        List<String> all = new java.util.ArrayList<>(List.of(Texts.welcome("<b>Asha"), Texts.stepRoles(),
                Texts.stepLocations(roles), Texts.stepExperience(roles, places), Texts.stepInternships(roles, places, 0),
                Texts.stepResume(), Texts.alertsOn(profile(List.of("C++"))), Texts.alertsOn(profile(List.of())),
                Texts.alertsOn(profile(List.of("Go")), 3), Texts.alertsOn(profile(List.of("Go")), 1),
                Texts.alertsOn(profile(List.of("Go")), 0), Texts.alertsPaused(profile(List.of("<Go>"))),
                Texts.prefs(profile(List.of("Go"))),
                Texts.editRoles(), Texts.editLocations(), Texts.editExperience(), Texts.editInternships(),
                Texts.minScorePrompt(), Texts.dailyCapPrompt(), Texts.uploadPrompt(), Texts.resumeRead(facts, 0),
                Texts.resumeRead(new ResumeFacts(List.of(), null, null, List.of()), 0), Texts.sameResume(profile(List.of("Go"))),
                Texts.sameResume(profile(List.of())), Texts.uploadCancelled(), Texts.skills(List.of()), Texts.skills(List.of("<x>")),
                Texts.stats(new UserStats(0, 0, 0, 0, 0, 0, null)), Texts.stats(new UserStats(1, 1, 0, 1, 1, 0, "K<8s>")),
                Texts.help(), Texts.confirmDelete(), Texts.deleted(), Texts.keptEverything(), Texts.needStart(),
                Texts.finishSetupFirst(), Texts.paused(), Texts.unpaused(), Texts.unknownCommand(), Texts.notACommand(),
                Texts.sendPdfFirst(), Texts.slowDown(), Texts.newUsersFull(), Texts.resumeBusy(), Texts.resumeFailed(), Texts.jobs(List.of(), NOW),
                Texts.jobs(List.of(openMatch("<Lead>", "R&D", "https://x.com/?a=<b>", null)), NOW)));
        for (var reason : io.github.yuvrajtiwary.earlybird.profiles.ResumeAnalyzer.ResumeException.Reason.values()) {
            all.add(Texts.resumeProblem(reason));
        }

        assertThat(all).allSatisfy(text -> {
            assertThat(text.length()).isLessThanOrEqualTo(4096);
            assertThat(HtmlBalance.unbalanced(text)).as(text).isEmpty();
        });
    }
}
