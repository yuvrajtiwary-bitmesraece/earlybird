package io.github.yuvrajtiwary.earlybird.profiles;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Removes contact details from resume text before it leaves our server for Gemini (spec section 3.8): emails,
 * phone numbers (Indian and international), links, address and PIN-code lines, a name-like first line (after any
 * "RESUME" heading), "Name:" / "Date of Birth:" style personal-details lines, and the name wherever it comes back.
 * Skills, dates and grades are what Gemini needs; who the person is and how to reach them isn't.
 *
 * <p>The rules lean towards keeping technical text: "Node.js/Express", "ASP.NET", "2021 - 2025" and
 * "CGPA 8.4" survive, which the tests pin down.
 */
public final class ContactStripper {

    private static final Pattern EMAIL = Pattern.compile("[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,}");

    private static final Pattern URL = Pattern.compile(
            "(?i)\\b(?:https?://|www\\.)\\S+"
                    // profile sites, with or without a scheme
                    + "|\\b(?:linkedin|github|gitlab|leetcode|codeforces|codechef|hackerrank|kaggle|medium|behance"
                    + "|dribbble|twitter|x|instagram|facebook|stackoverflow)\\.(?:com|net)(?:/\\S*)?"
                    // personal sites on common hosts
                    + "|\\b[\\w-]+\\.(?:github\\.io|vercel\\.app|netlify\\.app|herokuapp\\.com|pages\\.dev)\\S*"
                    // any domain followed by a path ("myname.dev/blog"), but only for common TLDs, so
                    // "Node.js/Express" is left alone
                    + "|\\b(?:[a-z0-9-]+\\.)+(?:com|in|io|dev|me|org|net|co|ai|app|xyz|tech|site)/\\S*");

    // A run of digits with phone-style separators; it's a phone if it holds 10 to 15 digits.
    private static final Pattern PHONE_CANDIDATE = Pattern.compile("(?<![\\w/])\\+?\\(?\\d[\\d\\s()-]{7,}\\d(?![\\w/])");
    private static final Pattern DIGIT_GROUP = Pattern.compile("\\d+");

    private static final Pattern PIN_CODE = Pattern.compile("\\b[1-9]\\d{2}\\s?\\d{3}\\b");
    private static final Pattern ADDRESS_LABEL = Pattern.compile(
            "(?i)\\b(address|residence|pin\\s*code|pincode|postal code|zip code|permanent address)\\b");
    private static final Set<String> ADDRESS_WORDS = Set.of(
            "road", "rd", "street", "st", "nagar", "sector", "colony", "apartment", "apartments", "apt", "flat",
            "block", "lane", "marg", "near", "opp", "opposite", "layout", "cross", "phase", "society", "house",
            "h.no", "village", "district", "dist", "tehsil", "taluk", "floor", "tower", "enclave", "vihar",
            "chowk", "plot", "landmark");
    // A PIN code next to a place name is an address ("Mumbai 400001"); "grew to 100000 users" is not.
    private static final Set<String> PLACE_WORDS = Set.of(
            "india", "bengaluru", "bangalore", "mumbai", "delhi", "noida", "gurugram", "gurgaon", "ghaziabad",
            "faridabad", "pune", "hyderabad", "secunderabad", "chennai", "kolkata", "ahmedabad", "jaipur", "lucknow",
            "kanpur", "patna", "ranchi", "bhubaneswar", "indore", "bhopal", "nagpur", "surat", "vadodara", "kochi",
            "coimbatore", "chandigarh", "thane", "mysuru", "mysore", "visakhapatnam", "vijayawada", "dehradun",
            "karnataka", "maharashtra", "telangana", "tamil", "nadu", "kerala", "gujarat", "rajasthan", "haryana",
            "punjab", "bihar", "jharkhand", "odisha", "bengal", "uttar", "pradesh", "madhya", "andhra", "assam",
            "uttarakhand", "goa");

    private static final Pattern NAME_TOKEN = Pattern.compile("\\p{Lu}[\\p{L}.'-]*|\\p{Lu}+");
    private static final Set<String> HEADERS = Set.of(
            "resume", "curriculum vitae", "cv", "profile", "summary", "professional summary", "education",
            "experience", "work experience", "skills", "technical skills", "objective", "career objective",
            "about me", "contact", "projects", "certifications", "achievements");
    private static final Pattern LEFTOVER_LABEL = Pattern.compile(
            "(?i)^[\\s|•·,:;/-]*(e-?mail|mail|phone|mobile|mob|tel|contact|linkedin|github|portfolio|website|web"
                    + "|blog|twitter|leetcode)?[\\s|•·,:;/-]*$");
    // "Personal Details" lines: "Name: Asha Kumari", "Father's Name: …". The value is remembered, so the name can be
    // removed where it comes back (the closing declaration).
    private static final Pattern NAME_LABEL = Pattern.compile(
            "(?i)^(?:(?:father|mother|husband|spouse|guardian)(?:'?s)?\\s+)?(?:full\\s+)?name\\s*[:–-]\\s*(.*)$");
    private static final Pattern PERSONAL_LABEL = Pattern.compile(
            "(?i)^(?:date\\s+of\\s+birth|birth\\s*date|d\\.?\\s?o\\.?\\s?b\\.?|gender|sex|marital\\s+status|religion"
                    + "|caste|nationality)\\s*[:–-]");
    private static final Pattern SEPARATORS = Pattern.compile("[|•·,;:]+");
    // A "name" made of these words is a job title on the first line ("Java Developer"), so it isn't searched for
    // elsewhere: that would cut the same words out of the experience section.
    private static final Set<String> TITLE_WORDS = Set.of(
            "engineer", "developer", "software", "student", "analyst", "manager", "intern", "designer", "scientist",
            "consultant", "data", "web", "full", "stack", "frontend", "backend", "devops", "cloud", "lead", "senior",
            "junior", "fresher", "graduate", "architect", "programmer", "tester", "qa");

    private ContactStripper() {}

    public static String strip(String text) {
        if (text == null || text.isBlank()) {
            return "";
        }
        List<String> kept = new ArrayList<>();
        List<String> names = new ArrayList<>();
        boolean nameChecked = false;
        boolean afterHeading = false;
        for (String rawLine : text.split("\\R")) {
            String line = rawLine.strip();
            if (line.isEmpty()) {
                kept.add("");
                continue;
            }
            // The first line that isn't a heading ("RESUME", "CURRICULUM VITAE") is where a name usually is. It's
            // judged with its contact details taken out, for headers that put "Asha Kumari | asha@x.com" on one line.
            if (!nameChecked && isHeader(line)) {
                afterHeading = true;
            } else if (!nameChecked) {
                nameChecked = true;
                String bare = removeContacts(line);
                if (!bare.equals(line)) {
                    bare = SEPARATORS.matcher(bare).replaceAll(" ").strip();
                }
                // Under a heading, one word is a skill or a title ("SKILLS" / "Java"), not a name.
                boolean oneWord = !bare.contains(" ");
                if (!bare.isEmpty() && looksLikeName(bare) && !(afterHeading && oneWord)) {
                    names.add(bare);
                    continue;
                }
            }
            Matcher label = NAME_LABEL.matcher(line);
            if (label.matches()) {
                names.add(label.group(1).strip());
                continue;
            }
            if (PERSONAL_LABEL.matcher(line).lookingAt() || looksLikeAddress(line)) {
                continue;
            }
            line = removeContacts(line);
            if (LEFTOVER_LABEL.matcher(line).matches()) {
                continue; // nothing left but "Email:" or separators
            }
            kept.add(line.replaceAll("\\s{2,}", " ").strip());
        }
        String out = String.join("\n", kept);
        for (String name : names) {
            out = removeName(out, name);
        }
        return out.replaceAll("[ \\t]*\\(\\s*\\)", "").replaceAll("\\n{3,}", "\n\n").strip();
    }

    private static boolean isHeader(String line) {
        return HEADERS.contains(line.toLowerCase(Locale.ROOT).replaceAll("[\\s:]+$", ""));
    }

    private static String removeContacts(String line) {
        line = EMAIL.matcher(line).replaceAll("");
        line = URL.matcher(line).replaceAll("");
        return removePhones(line);
    }

    /** Removes a found name (two or more words, any case and spacing) wherever it appears again. */
    private static String removeName(String text, String name) {
        List<String> words = new ArrayList<>();
        for (String w : name.split("[\\s.]+")) {
            if (w.length() >= 2) {
                words.add(w);
            }
        }
        if (words.size() < 2 || words.stream().anyMatch(w -> TITLE_WORDS.contains(w.toLowerCase(Locale.ROOT)))) {
            return text;
        }
        String phrase = String.join("[\\s.]+", words.stream().map(Pattern::quote).toList());
        return Pattern.compile("(?iu)(?<!\\p{L})" + phrase + "(?!\\p{L})").matcher(text).replaceAll("");
    }

    static boolean looksLikeName(String line) {
        if (line.length() > 40 || line.matches(".*\\d.*") || isHeader(line)) {
            return false;
        }
        // Up to 6 words, for names with initials ("Dr. A. P. J. Kalam"). The risks are lopsided: dropping a
        // capitalized title line costs little, while sending a name to a third party is a privacy failure.
        String[] tokens = line.split("\\s+");
        if (tokens.length > 6) {
            return false;
        }
        for (String token : tokens) {
            if (!NAME_TOKEN.matcher(token).matches()) {
                return false;
            }
        }
        return true;
    }

    static boolean looksLikeAddress(String line) {
        if (ADDRESS_LABEL.matcher(line).find()) {
            return true;
        }
        String lower = line.toLowerCase(Locale.ROOT);
        int addressWords = 0;
        boolean place = false;
        for (String word : lower.split("[^a-z.]+")) {
            String w = word.replaceAll("\\.$", "");
            if (ADDRESS_WORDS.contains(w)) {
                addressWords++;
            }
            place |= PLACE_WORDS.contains(w);
        }
        boolean pin = PIN_CODE.matcher(line).find();
        return (pin && (line.contains(",") || addressWords > 0 || place)) || addressWords >= 2;
    }

    private static String removePhones(String line) {
        Matcher m = PHONE_CANDIDATE.matcher(line);
        StringBuilder out = new StringBuilder();
        while (m.find()) {
            m.appendReplacement(out, isPhone(m.group()) ? "" : Matcher.quoteReplacement(m.group()));
        }
        m.appendTail(out);
        return out.toString();
    }

    private static boolean isPhone(String candidate) {
        int digits = candidate.replaceAll("\\D", "").length();
        if (digits < 10 || digits > 15) {
            return false;
        }
        // "2019 2020 2021" or "2021 - 2025 2025-2027" are years, not a phone number.
        Matcher groups = DIGIT_GROUP.matcher(candidate);
        boolean allYears = true;
        while (groups.find()) {
            String g = groups.group();
            if (!(g.length() == 4 && (g.startsWith("19") || g.startsWith("20")))) {
                allYears = false;
            }
        }
        return !allYears;
    }
}
