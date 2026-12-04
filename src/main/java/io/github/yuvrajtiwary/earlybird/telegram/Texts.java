package io.github.yuvrajtiwary.earlybird.telegram;

import static io.github.yuvrajtiwary.earlybird.common.Html.escape;

import io.github.yuvrajtiwary.earlybird.alerts.AlertFormatter;
import io.github.yuvrajtiwary.earlybird.common.PrepLink;
import io.github.yuvrajtiwary.earlybird.matching.RecentMatches;
import io.github.yuvrajtiwary.earlybird.persistence.AlertRepository.UserStats;
import io.github.yuvrajtiwary.earlybird.persistence.Profile;
import io.github.yuvrajtiwary.earlybird.persistence.RoleCategory;
import io.github.yuvrajtiwary.earlybird.profiles.LocationChoice;
import io.github.yuvrajtiwary.earlybird.profiles.ProfileService;
import io.github.yuvrajtiwary.earlybird.profiles.ResumeAnalyzer.ResumeException;
import io.github.yuvrajtiwary.earlybird.profiles.ResumeFacts;
import java.time.Duration;
import java.time.Instant;
import java.util.Collection;
import java.util.List;

/**
 * Every message the bot sends, in one place, as Telegram HTML. Anything not written by us (names, skills)
 * goes through {@link io.github.yuvrajtiwary.earlybird.common.Html#escape}.
 *
 * <p>House style (issue #10): quiet and plain. A bold headline, short plain lines, a blank line between parts,
 * italics for asides. No emoji in the text; the alert's logo card carries the visual weight.
 */
final class Texts {

    static final String CONSENT = "<i>Your resume text, with email, phone and links removed, is sent to Google's "
            + "Gemini API to extract your skills. The file isn't stored. /delete erases everything.</i>";

    /** Fledgling, EarlyBird's sibling for AI mock interviews (issue #96). */
    static final String FLEDGLING = "https://ai-mock-interview-dev2.vercel.app/";

    static final int STEPS = 5;
    /** A profile card shows this many skills, then "+N more", so a 40-skill resume doesn't swamp it. */
    static final int SKILLS_IN_CARD = 10;

    private Texts() {}

    // ------------------------------------------------------------------------------------ before Start

    /** The line on the bot's profile page and under shared links: plain text, at most 120 characters. */
    static String botShortDescription() {
        return "New tech, product and analyst jobs in India, sent minutes after going live and matched to your skills. "
                + "Free, no spam.";
    }

    /** The text in an empty chat with the bot, above Start: plain text, at most 512 characters. */
    static String botDescription() {
        return """
                EarlyBird watches the careers pages of hundreds of tech companies and messages you within minutes \
                when a job that fits you goes live, in India or remote.

                • Matched to your roles, cities, experience and skills
                • Your match score, and the skills you're missing
                • Strong matches at once, the rest in an 8 PM digest
                • Reads your resume's skills, never keeps the file
                • Practice the interview free on Fledgling

                Free, and you can erase everything at any time.
                Tap Start: setup takes about a minute.""";
    }

    // ------------------------------------------------------------------------------------ onboarding

    /**
     * Sent with one button, Set up my alerts; the five steps then appear in this same message (issue #45). The
     * card above it carries the promise (issue #47), so this says how, in one sentence, and what's kept.
     */
    static String welcome(String firstName) {
        String name = firstName == null || firstName.isBlank() ? "" : ", " + escape(firstName);
        return "<b>Welcome to EarlyBird" + name + "</b>\n\n"
                + "I watch the careers pages of hundreds of tech companies and message you within minutes when a job "
                + "that fits you opens, with your match score and the skills you're missing.\n\n"
                + "<i>Five quick questions, about a minute. I keep your answers and your resume's skills, never the "
                + "file, and /delete erases everything.</i>";
    }

    /** "<b>Roles</b> · step 1 of 5". The first line is what stays once the step is answered. */
    static String step(int n, String name) {
        return "<b>" + name + "</b> · step " + n + " of " + STEPS;
    }

    // Each step's card asks the question (issue #47), so the text only says what to do, then the answers so far.

    static String stepRoles() {
        return step(1, "Roles") + "\nPick all that fit, then tap Next.";
    }

    static String stepLocations(Collection<RoleCategory> roles) {
        return step(2, "Locations") + "\nPick all that fit, then tap Next." + soFar(roles, null, null);
    }

    static String stepExperience(Collection<RoleCategory> roles, Collection<LocationChoice> locations) {
        return step(3, "Experience") + "\nTap the closest. Count full-time work only." + soFar(roles, locations, null);
    }

    static String stepInternships(Collection<RoleCategory> roles, Collection<LocationChoice> locations, double years) {
        return step(4, "Internships") + "\nShould I send internships too?" + soFar(roles, locations, years);
    }

    static String stepResume() {
        return step(5, "Resume") + "\nSend it as a PDF with the paperclip. I'll read your skills, so every alert "
                + "shows your match and what you're missing.\n\n" + CONSENT;
    }

    /**
     * The answers so far, under the question: the setup message changes in place, so the earlier steps are no
     * longer on screen. Only our own labels go in, so nothing needs escaping.
     */
    private static String soFar(Collection<RoleCategory> roles, Collection<LocationChoice> locations, Double years) {
        StringBuilder text = new StringBuilder("\n\n<i>Roles: ").append(roles(roles));
        if (locations != null) {
            text.append("\nLocations: ").append(locations(locations));
        }
        if (years != null) {
            text.append("\nExperience: ").append(Labels.experience(years));
        }
        return text.append("</i>").toString();
    }

    static String alertsOn(Profile p) {
        return alertsOn(p, -1);
    }

    /**
     * @param openMatches how many open jobs that already match were just sent, which arrive right after this
     *                    message; 0 if none; -1 to say nothing about them (e.g. /start once set up)
     */
    static String alertsOn(Profile p, int openMatches) {
        StringBuilder text = new StringBuilder("<b>Alerts are on</b>\n\n")
                .append(profileCard(p)).append("\n\n")
                .append("I'll message you here within minutes when a matching job opens.");
        if (openMatches == 1) {
            text.append("\n<b>One open job already matches you.</b> It's coming up next.");
        } else if (openMatches > 1) {
            text.append("\n<b>").append(openMatches).append(" open jobs already match you.</b> They're coming up next.");
        } else if (openMatches == 0) {
            text.append("\nNothing open matches you right now, so the first one will be brand new.");
        }
        // Fledgling (issue #96): said once, here and in /help, where it helps; never on every alert's text.
        text.append("\n\nWhen an interview comes up, practice it free on <a href=\"" + FLEDGLING
                + "\">Fledgling</a>, EarlyBird's sibling for AI mock interviews.");
        return text.append("\n<i>/jobs best matches · /prefs change anything · /help all commands</i>").toString();
    }

    /** /start while alerts are paused (issue #183): /start doesn't switch them back on, so it mustn't say they're on. */
    static String alertsPaused(Profile p) {
        return "<b>Alerts are paused</b>\n\n" + profileCard(p) + "\n\n"
                + "I'll stay quiet until you send /unpause."
                + "\n<i>/jobs best matches · /prefs change anything · /help all commands</i>";
    }

    // ------------------------------------------------------------------------------------ preferences

    static String prefs(Profile p) {
        return "<b>Your preferences</b>\n\n"
                + profileCard(p) + "\n"
                + "Instant alerts from: " + p.minScore() + "% match\n"
                + "Daily cap: " + p.dailyCap() + " alerts\n\n"
                + "<i>Tap what you'd like to change.</i>";
    }

    private static String profileCard(Profile p) {
        String skills = p.skills().isEmpty()
                ? "none yet, send /upload with your resume"
                : skillList(p.skills(), SKILLS_IN_CARD);
        return "Roles: " + roles(p.roles()) + "\n"
                + "Locations: " + locations(ProfileService.locations(p)) + "\n"
                + "Experience: " + Labels.experience(p.yearsExperience()) + "\n"
                + "Internships: " + (p.includeInternships() ? "included" : "not included") + "\n"
                + "Skills: " + skills;
    }

    static String editRoles() {
        return "<b>Roles</b>\nPick all that fit, then tap Done.";
    }

    static String editLocations() {
        return "<b>Locations</b>\nPick all that fit, then tap Done.";
    }

    static String editExperience() {
        return "<b>Experience</b>\nHow much full-time work experience do you have?";
    }

    static String editInternships() {
        return "<b>Internships</b>\nShould I include internships?";
    }

    static String minScorePrompt() {
        return "<b>Instant alert threshold</b>\n"
                + "Jobs matching at least this much reach you at once. Lower matches, from 40%, wait for the "
                + "8 PM digest.";
    }

    static String dailyCapPrompt() {
        return "<b>Daily cap</b>\nThe most instant alerts you'll get in a day. Extra matches wait for the 8 PM digest.";
    }

    // ------------------------------------------------------------------------------------ resume and skills

    static String uploadPrompt() {
        return "<b>Upload your resume</b>\nSend it as a PDF, up to 5 MB.\n\n" + CONSENT;
    }

    static String resumeRead(ResumeFacts facts, double chosenYears) {
        StringBuilder text = new StringBuilder();
        if (facts.skills().isEmpty()) {
            text.append("<b>Resume read</b>\nI couldn't find specific skills in it. Add them with "
                    + "<code>/skills add Java, SQL</code>.");
        } else {
            text.append("<b>Resume read: ").append(facts.skills().size())
                    .append(facts.skills().size() == 1 ? " skill" : " skills").append("</b>\n")
                    .append(skillList(facts.skills(), Integer.MAX_VALUE));
        }
        StringBuilder details = new StringBuilder();
        if (facts.graduationYear() != null) {
            details.append("Graduation: ").append(facts.graduationYear()).append("\n");
        }
        if (facts.yearsExperience() != null) {
            details.append("Full-time experience on the resume: about ")
                    .append(formatYears(facts.yearsExperience())).append("\n");
            if (Math.abs(facts.yearsExperience() - chosenYears) >= 1.0) {
                details.append("<i>You picked \"").append(Labels.experience(chosenYears))
                        .append("\". Change it in /prefs if that's not right.</i>\n");
            }
        }
        if (!details.isEmpty()) {
            text.append("\n\n").append(details.toString().strip());
        }
        return text.append("\n\n<i>Fix anything with</i> <code>/skills add Kafka</code> <i>or</i> "
                + "<code>/skills remove PHP</code>").toString();
    }

    static String sameResume(Profile p) {
        return "<b>Same resume as last time</b>, so nothing changed.\n"
                + (p.skills().isEmpty() ? "No skills saved." : "Skills: " + skillList(p.skills(), Integer.MAX_VALUE));
    }

    static String resumeProblem(ResumeException.Reason reason) {
        return switch (reason) {
            case NOT_A_PDF -> "That doesn't look like a readable PDF. Try exporting your resume as a PDF again.";
            case PASSWORD_PROTECTED -> "That PDF is password-protected. Please send a version without a password.";
            case NO_TEXT -> "I couldn't find any text in that PDF; it may be a scanned image. Please send a PDF "
                    + "exported from Word or Google Docs.";
            case TOO_SLOW -> "That PDF took too long to read. Please try a smaller file.";
            case READER_BUSY -> resumeBusy();
            case AI_BUSY -> "The AI service I use is busy right now. Please send the file again in a few minutes.";
            case AI_BUDGET_USED_UP -> "I've reached today's limit for reading resumes. Please try again in a few hours.";
        };
    }

    static String uploadCancelled() {
        return "Upload cancelled.";
    }

    static String skills(List<String> skills) {
        String edit = "<i>Edit with</i> <code>/skills add Kafka, Docker</code> <i>or</i> <code>/skills remove PHP</code>";
        if (skills.isEmpty()) {
            return "<b>Your skills</b>\nNone saved yet. Send /upload and I'll read them from your resume.\n\n" + edit;
        }
        return "<b>Your skills (" + skills.size() + ")</b>\n" + skillList(skills, Integer.MAX_VALUE) + "\n\n" + edit;
    }

    // ------------------------------------------------------------------------------------ stats and help

    static String stats(UserStats s) {
        if (s.total() == 0) {
            return "<b>Your last 7 days</b>\nNo alerts yet. Jobs that match you will show up here.";
        }
        StringBuilder text = new StringBuilder("<b>Your last 7 days</b>\n")
                .append(s.total()).append(s.total() == 1 ? " alert: " : " alerts: ")
                .append(s.instant()).append(" instant, ").append(s.digest()).append(" in digests");
        int rated = s.relevant() + s.notRelevant();
        if (rated > 0) {
            text.append("\n").append(s.relevant()).append(" of ").append(rated).append(" rated relevant");
        }
        if (s.mostMissingSkill() != null) {
            text.append("\nMost-missed skill: ").append(escape(s.mostMissingSkill()));
        }
        return text.toString();
    }

    /** /jobs (issue #14): the user's best open matches, each title linking straight to the posting. */
    static String jobs(List<RecentMatches.OpenMatch> matches, Instant now) {
        return jobs(matches, now, new PrepLink(null));
    }

    /**
     * /jobs with a prep link (issue #102): each match ends its score line with a Mock interview link, the same one
     * the alert's button opens. A blank template leaves it out.
     */
    static String jobs(List<RecentMatches.OpenMatch> matches, Instant now, PrepLink prepLink) {
        if (matches.isEmpty()) {
            return "<b>Your best open matches</b>\n"
                    + "Nothing open matches your profile right now. Adding cities or roles in /prefs widens the search.\n\n"
                    + "<i>New jobs still reach you as alerts the moment they go live.</i>";
        }
        StringBuilder text = new StringBuilder("<b>Your best open matches</b>\n")
                .append(matches.size()).append(matches.size() == 1 ? " open job" : " open jobs")
                .append(" from the last 30 days, best first.\n");
        for (RecentMatches.OpenMatch m : matches) {
            text.append("\n<b><a href=\"").append(escape(m.url())).append("\">").append(escape(m.title())).append("</a></b>\n")
                    .append(escape(m.company())).append(" · ")
                    .append(escape(AlertFormatter.place(m.cities(), m.locationRaw(), m.workMode()))).append('\n')
                    .append(m.score()).append("% match");
            if (m.postedAt() != null) {
                text.append(" · posted ").append(AlertFormatter.ago(m.postedAt(), now));
            }
            String practice = prepLink.forJob(m.title(), m.company(), List.of());
            if (practice != null) {
                text.append(" · <a href=\"").append(escape(practice)).append("\">Mock interview ↗</a>");
            }
            text.append('\n');
        }
        return text.append("\n<i>New jobs still reach you as alerts the moment they go live.</i>").toString();
    }

    static String help() {
        return """
                <b>Commands</b>
                /jobs – your best open matches right now
                /prefs – roles, locations, experience, threshold
                /skills – see or edit your skills
                /upload – read skills from your resume
                /pause – stop alerts for now
                /unpause – start them again
                /stats – your last 7 days
                /delete – erase everything about you
                /cancel – stop what you're doing

                <i>Interview coming up? Practice it free on <a href="%s">Fledgling</a>, EarlyBird's sibling.</i>\
                """.formatted(FLEDGLING);
    }

    // ------------------------------------------------------------------------------------ account

    static String confirmDelete() {
        return "<b>Delete everything?</b>\n"
                + "This permanently erases your profile, preferences, skills and alert history. There's no undo.";
    }

    static String deleted() {
        return "<b>Done.</b> Everything EarlyBird stored about you has been deleted.\n"
                + "<i>Send /start if you ever want alerts again.</i>";
    }

    static String keptEverything() {
        return "Kept everything. Nothing was deleted.";
    }

    /** Also shown as a callback toast, which is plain text: no HTML here. */
    static String needStart() {
        return "Send /start to set up EarlyBird.";
    }

    /** Past the hourly ceiling on new users (issue #56). */
    static String newUsersFull() {
        return "<b>EarlyBird is full for the moment</b>\n"
                + "A lot of people joined in the last hour. Please send /start again in about an hour.";
    }

    /** Another resume is being read and this one waited its turn too long (issue #56). */
    static String resumeBusy() {
        return "Lots of resumes are being read right now. Please send yours again in a minute.";
    }

    /** Reading a resume failed in a way we didn't foresee (issue #183): a bug or the database, not the file. */
    static String resumeFailed() {
        return "I couldn't read your resume just now. Please send it again in a minute.";
    }

    /** This person has sent several new resumes today (issue #131); {@code wait} until the next can be read. */
    static String resumeLimit(Duration wait) {
        long hours = Math.max(1, (wait.toMinutes() + 59) / 60);
        return "You've sent a few new resumes today, so I'll read the next one in about " + hours
                + (hours == 1 ? " hour" : " hours") + ". The skills from your last one stay as they are.";
    }

    static String finishSetupFirst() {
        return "Let's finish setting up first. Send /start to pick up where you left off.";
    }

    static String paused() {
        return "<b>Alerts paused.</b>\nI'll stay quiet until you send /unpause.";
    }

    static String unpaused() {
        return "<b>Alerts are back on.</b>\nI'll message you when a matching job goes live.";
    }

    static String unknownCommand() {
        return "I don't know that one. /help lists what I can do.";
    }

    static String notACommand() {
        return "I work with commands and buttons. /help lists them.";
    }

    static String sendPdfFirst() {
        return "To upload a resume, send /upload first.";
    }

    /** Also shown as a callback toast, which is plain text: no HTML here. */
    static String slowDown() {
        return "You're going quickly. Give me a few seconds.";
    }

    // ------------------------------------------------------------------------------------ pieces

    static String roles(Collection<RoleCategory> roles) {
        return roles.isEmpty() ? "none" : String.join(", ", roles.stream().map(Labels::role).toList());
    }

    static String locations(Collection<LocationChoice> locations) {
        return locations.isEmpty() ? "none" : String.join(", ", locations.stream().map(LocationChoice::label).toList());
    }

    /** "Java, Spring Boot, SQL", escaped; past {@code max}, "… +N more". */
    static String skillList(List<String> skills, int max) {
        String shown = escape(String.join(", ", skills.size() > max ? skills.subList(0, max) : skills));
        return skills.size() > max ? shown + " +" + (skills.size() - max) + " more" : shown;
    }

    static String formatYears(double years) {
        return (years == Math.floor(years) ? String.valueOf((long) years) : String.valueOf(years))
                + (years == 1.0 ? " year" : " years");
    }
}
