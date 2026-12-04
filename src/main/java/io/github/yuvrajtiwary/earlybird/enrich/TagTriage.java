package io.github.yuvrajtiwary.earlybird.enrich;

import io.github.yuvrajtiwary.earlybird.persistence.Posting;
import io.github.yuvrajtiwary.earlybird.persistence.PostingTags.Seniority;
import io.github.yuvrajtiwary.earlybird.persistence.RoleCategory;
import io.github.yuvrajtiwary.earlybird.poller.CatchUp;
import java.time.Duration;
import java.time.Instant;
import java.util.regex.Pattern;

/**
 * Which postings are worth a Gemini call (issue #116). The free tier allows 500 calls a day, and we stop at 400.
 * On 2026-12-01 every new posting from about 900 boards went to Gemini, mostly one or two per call, and the nightly
 * catch-up used up the rest of the day's calls. Yet a posting reaches a user only if it is in India or remote, a
 * tech role, and not senior. About 9 in 10 new postings are none of those, which the keyword tagger can tell from
 * the title and location alone, and its tags for them are good enough.
 *
 * <p>The screen uses the keyword tagger's own role and seniority rules, so a posting it skips gets tags that agree:
 * a senior title is tagged senior. Since issue #188 those reach users with the years for them, and the keyword tags
 * (role, seniority, stated years, place and skills) are enough for that; Gemini's calls stay with the early-career
 * postings, where the finer points (fresher-friendly, internship or not) decide who gets them.
 */
final class TagTriage {

    /** First seen this recently: a new posting, which may send instant alerts. Older ones are the catch-up's. */
    static final Duration FRESH = Duration.ofHours(1);
    /** Calls kept for new postings: older ones use Gemini only while more than this many are left today. */
    static final int BACKLOG_RESERVE = 100;

    private static final Pattern REMOTE = words(
            "remote|anywhere|worldwide|distributed|global|apac|asia|asia pacific|work from home|wfh");
    /** Word stems that mark a tech title wherever they appear ("engineer" also covers "engineering"). */
    private static final Pattern TECH_STEMS = Pattern.compile("engineer|develop|software|programm|scientist"
            + "|machine learning|deep learning|devops|devsecops|cloud|secur|cyber|threat|vulnerab|malware|forensic"
            + "|automation|technical|technolog|firmware|embedded|infrastructure|database|analytics|vlsi|silicon"
            + "|verification|hardware|electronic|robotic|blockchain", Pattern.CASE_INSENSITIVE);
    /** Short or common words that mark a tech (or entry-level) title only as whole words. */
    private static final Pattern TECH_WORDS = words("data|tech|test|testing|tester|intern|internship|interns|trainee"
            + "|trainees|graduate|graduates|fresher|freshers|apprentice|campus|new grad|android|ios|mobile|web"
            + "|frontend|front-end|front end|backend|back-end|back end|full stack|fullstack|full-stack|platform|system"
            + "|systems|network|networking|application|applications|support|admin|administrator|sde|sdet|sre|qa|ml"
            + "|ai|it|ui|ux|mts|dba|bi|llm|genai|etl|rtl|asic|fpga|aws|azure|gcp|java|python|react|node|golang|php"
            + "|sap|erp|game|soc|gsoc|noc|siem|secops");
    /** "Member of Technical Staff" is a title at every level, not staff+. */
    private static final Pattern TECHNICAL_STAFF = Pattern.compile("technical staff", Pattern.CASE_INSENSITIVE);

    private TagTriage() {}

    /** True if the posting could reach some user, so Gemini's tags are worth a call. */
    static boolean worthAsking(Posting p) {
        String title = p.title() == null ? "" : p.title();
        return placeCouldFit(p.locationRaw()) && !seniorOnly(title) && looksTech(title);
    }

    /** Users choose Indian cities or remote; a blank location could be either. */
    static boolean placeCouldFit(String location) {
        return location == null || location.isBlank() || CatchUp.isIndian(location) || REMOTE.matcher(location).find();
    }

    /** A senior or staff+ title, by the keyword tagger's rules. "Senior Intern" is an intern. */
    static boolean seniorOnly(String title) {
        Seniority seniority = FallbackTagger.seniority(TECHNICAL_STAFF.matcher(title).replaceAll(""));
        return seniority == Seniority.SENIOR || seniority == Seniority.STAFF_PLUS;
    }

    /** A title the keyword tagger gives a tech role, or one with a broader tech word. */
    static boolean looksTech(String title) {
        return FallbackTagger.role(title) != RoleCategory.OTHER
                || TECH_STEMS.matcher(title).find() || TECH_WORDS.matcher(title).find();
    }

    /** First seen within the last hour: tagged ahead of the catch-up's older postings. */
    static boolean isFresh(Posting p, Instant now) {
        return p.firstSeenAt() != null && !p.firstSeenAt().isBefore(now.minus(FRESH));
    }

    private static Pattern words(String alternatives) {
        return Pattern.compile("(?<![a-z0-9])(?:" + alternatives + ")(?![a-z0-9])", Pattern.CASE_INSENSITIVE);
    }
}
