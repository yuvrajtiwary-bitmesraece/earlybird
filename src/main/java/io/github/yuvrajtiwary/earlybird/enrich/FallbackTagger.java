package io.github.yuvrajtiwary.earlybird.enrich;

import io.github.yuvrajtiwary.earlybird.common.Cities;
import io.github.yuvrajtiwary.earlybird.persistence.Posting;
import io.github.yuvrajtiwary.earlybird.persistence.PostingTags;
import io.github.yuvrajtiwary.earlybird.persistence.PostingTags.EmploymentType;
import io.github.yuvrajtiwary.earlybird.persistence.PostingTags.RemoteScope;
import io.github.yuvrajtiwary.earlybird.persistence.PostingTags.Seniority;
import io.github.yuvrajtiwary.earlybird.persistence.PostingTags.Tagger;
import io.github.yuvrajtiwary.earlybird.persistence.PostingTags.WorkMode;
import io.github.yuvrajtiwary.earlybird.persistence.RoleCategory;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Tags without AI (spec 3.7), used when Gemini is unavailable or the daily budget is spent. Keyword rules on
 * the title, location and description: rougher than the model, but deterministic, instant and free, so
 * alerts keep flowing. Results are marked {@code tagger = fallback}.
 */
public class FallbackTagger {

    /**
     * Product, program and project manager titles (issue #174). They name a job family, not a level: "manager" here
     * isn't a people manager, so it says nothing about seniority.
     */
    private static final String PM_TITLES = "product manager|product owner|program manager|programme manager"
            + "|project manager|product management|program management";

    /** A level written straight after a title code: "SDE1", "SDE-2", "SDET II", "MTS 1" (issue #186). */
    private static final String LEVEL = "(?:[- ]?(?:[1-4]|i{1,3}|iv))?";

    /** First matching rule wins, so specific roles come before generic "software engineer". */
    private static final Map<RoleCategory, Pattern> ROLE_RULES = new LinkedHashMap<>();

    static {
        // Issue #174: managers first, so "Engineering Manager, Android" and "Product Manager, Mobile" aren't mobile.
        ROLE_RULES.put(RoleCategory.ENGINEERING_MANAGEMENT, words("engineering manager|software development manager"
                + "|manager,? (?:software )?engineering|head of engineering|director,? (?:of )?engineering"
                + "|engineering director|vp,? (?:of )?engineering|engineering lead"));
        ROLE_RULES.put(RoleCategory.PRODUCT_MANAGEMENT, words(PM_TITLES));
        ROLE_RULES.put(RoleCategory.SECURITY, words("security|appsec|penetration|pentest|infosec|soc analyst"
                + "|identity (?:&|and) access|iam engineer"));
        // Issue #186: MLOps before data science, Kubernetes and cloud operations/architecture here.
        ROLE_RULES.put(RoleCategory.DEVOPS_SRE_CLOUD, words("devops|sre|site reliability|platform engineer|cloud engineer"
                + "|infrastructure|devsecops|mlops|ml ops|kubernetes|cloud operations|cloud architect(?:ure)?"));
        ROLE_RULES.put(RoleCategory.DATA_SCIENCE_ML, words("machine learning|ml engineer|data scientist|ai engineer|research scientist|nlp|computer vision|deep learning|applied scientist"));
        ROLE_RULES.put(RoleCategory.DATA_ENGINEERING, words("data engineer|data engg|analytics engineer|etl|big data|data platform"));
        // After data engineering, so a "Data Analytics Engineer" stays an engineer; after security, for SOC analysts.
        ROLE_RULES.put(RoleCategory.DATA_ANALYSIS, words("data analyst|business analyst|product analyst|bi analyst"
                + "|business intelligence|analytics analyst|reporting analyst|insights analyst|data analytics"
                + "|business analytics|business analysis|mis analyst"));
        ROLE_RULES.put(RoleCategory.MOBILE, words("android|ios|mobile|flutter|react native"));
        ROLE_RULES.put(RoleCategory.QA_TEST, words("qa|quality assurance|test engineer|sdet" + LEVEL + "|tester|automation test"));
        ROLE_RULES.put(RoleCategory.EMBEDDED, words("embedded|firmware|fpga|asic|hardware engineer"));
        ROLE_RULES.put(RoleCategory.FULLSTACK, words("full stack|fullstack|full-stack"));
        ROLE_RULES.put(RoleCategory.FRONTEND, words("frontend|front-end|front end|ui engineer|react developer|web developer"));
        // Issue #186: "SDE1", "Software Engineering", "SW Development Engineer", "Software Engr", "Developers",
        // "Forward Deployed Engineer" and "Member of Technical Staff" are software engineers too.
        ROLE_RULES.put(RoleCategory.BACKEND, words("backend|back-end|back end|software engineer(?:ing)?|software engr"
                + "|software engg|software developer|software development|(?:sw|software) development engineer"
                + "|sw engineer|sde" + LEVEL + "|mts" + LEVEL + "|member of technical staff|developers?|programmer"
                + "|engineer, software|java developer|python developer|forward deployed engineer"));
    }


    private static final Pattern INTERN = words("intern|internship|apprentice");
    /**
     * Issue #186: in India a "Graduate Engineer Trainee" or "Trainee Software Engineer" is a full-time fresher job,
     * not an internship.
     */
    private static final Pattern NEW_GRAD = words("new grad|graduate|fresher|freshers|campus|entry level|entry-level"
            + "|university|trainee|trainees");
    private static final Pattern JUNIOR = words("junior|jr|associate|sde[- ]?i|sde[- ]?1|sdet[- ]?i|sdet[- ]?1"
            + "|mts[- ]?1|engineer[- ]i|engineer[- ]1|developer[- ]i|level 1");
    private static final Pattern STAFF_PLUS = words("staff|principal|architect|director|head of|vp|vice president|manager");
    /**
     * Issue #174: "manager" that isn't a level: product, program and project managers, and the assistant and deputy
     * manager grades Indian employers give analysts with a few years' experience. Replaced before the seniority rules
     * read a title.
     */
    private static final Pattern MANAGER_NOT_A_LEVEL = words("product manager|product owner|program manager"
            + "|programme manager|project manager|assistant manager|asst\\.? manager|deputy manager");
    private static final Pattern SENIOR = words("senior|sr|lead");
    /** A number of years, possibly decimal ("1.5"); never starts inside another number ("1.5" is not "5"). */
    private static final String YEAR_NUMBER = "(?<![\\d.])(\\d{1,2}(?:\\.\\d)?)";
    private static final Pattern YEARS = Pattern.compile(YEAR_NUMBER
            + "\\s*(?:\\+|plus)?\\s*(?:(?:-|–|to)\\s*(\\d{1,2}(?:\\.\\d)?)\\s*)?\\+?\\s*(?:years|yrs|year)", Pattern.CASE_INSENSITIVE);
    /** A range that starts in months: "06 months - 1.5 years". */
    private static final Pattern MONTHS_TO_YEARS = Pattern.compile(
            "(?<![\\d.])(\\d{1,2})\\s*months?\\s*(?:-|–|to)\\s*(\\d{1,2}(?:\\.\\d)?)\\s*\\+?\\s*(?:years|yrs|year)",
            Pattern.CASE_INSENSITIVE);
    /** "Freshers to 2 years", "Fresher - 3 yrs": a range that starts at none (issue #186). */
    private static final Pattern FRESHER_TO_YEARS = Pattern.compile(
            "(?<![a-z])freshers?\\s*(?:-|–|to)\\s*(\\d{1,2}(?:\\.\\d)?)\\s*\\+?\\s*(?:years|yrs|year)",
            Pattern.CASE_INSENSITIVE);
    /**
     * Issue #205: "up to 2 years", "less than 2 years", "max 2 years" or "2 years or less" is a ceiling, not a floor:
     * 0 to 2 years. Read just before or just after a single number of years.
     */
    private static final Pattern UPPER_BOUND_BEFORE = Pattern.compile(
            "(?i)(?:up\\s*to|upto|less\\s+than|under|below|max(?:imum)?(?:\\s+of)?|at\\s+most|not\\s+more\\s+than"
                    + "|no\\s+more\\s+than)\\s*:?\\s*$");
    private static final Pattern UPPER_BOUND_AFTER = Pattern.compile(
            "(?i)^\\s*(?:of\\s+\\w+\\s+)?(?:or\\s+(?:less|below|fewer)|max(?:imum)?\\b)");
    private static final Pattern FRESHER_TEXT = words("fresher|freshers|recent graduate|new grad|entry level|0-1 years?|0-2 years?|0 to 2 years");

    private static final Map<String, String> COUNTRIES = Map.ofEntries(
            Map.entry("india", "IN"), Map.entry("united states", "US"), Map.entry("usa", "US"), Map.entry("united kingdom", "GB"),
            Map.entry("uk", "GB"), Map.entry("canada", "CA"), Map.entry("germany", "DE"), Map.entry("singapore", "SG"),
            Map.entry("ireland", "IE"), Map.entry("netherlands", "NL"), Map.entry("france", "FR"), Map.entry("spain", "ES"),
            Map.entry("australia", "AU"), Map.entry("japan", "JP"), Map.entry("brazil", "BR"), Map.entry("poland", "PL"),
            Map.entry("united arab emirates", "AE"), Map.entry("uae", "AE"), Map.entry("israel", "IL"),
            // Issue #186: more places remote jobs name, so "Remote - Philippines" isn't read as open to India.
            Map.entry("philippines", "PH"), Map.entry("mexico", "MX"), Map.entry("argentina", "AR"),
            Map.entry("colombia", "CO"), Map.entry("chile", "CL"), Map.entry("portugal", "PT"),
            Map.entry("italy", "IT"), Map.entry("sweden", "SE"), Map.entry("denmark", "DK"), Map.entry("norway", "NO"),
            Map.entry("finland", "FI"), Map.entry("switzerland", "CH"), Map.entry("austria", "AT"),
            Map.entry("belgium", "BE"), Map.entry("czech republic", "CZ"), Map.entry("czechia", "CZ"),
            Map.entry("romania", "RO"), Map.entry("ukraine", "UA"), Map.entry("turkey", "TR"),
            Map.entry("south africa", "ZA"), Map.entry("nigeria", "NG"), Map.entry("kenya", "KE"),
            Map.entry("egypt", "EG"), Map.entry("saudi arabia", "SA"), Map.entry("vietnam", "VN"),
            Map.entry("indonesia", "ID"), Map.entry("malaysia", "MY"), Map.entry("thailand", "TH"),
            Map.entry("china", "CN"), Map.entry("hong kong", "HK"), Map.entry("taiwan", "TW"),
            Map.entry("south korea", "KR"), Map.entry("new zealand", "NZ"), Map.entry("pakistan", "PK"),
            Map.entry("bangladesh", "BD"), Map.entry("sri lanka", "LK"), Map.entry("costa rica", "CR"),
            Map.entry("peru", "PE"), Map.entry("hungary", "HU"), Map.entry("greece", "GR"),
            Map.entry("serbia", "RS"), Map.entry("bulgaria", "BG"), Map.entry("croatia", "HR"),
            Map.entry("estonia", "EE"), Map.entry("lithuania", "LT"), Map.entry("luxembourg", "LU"));

    /** Country codes that are also Indian state codes ("Gurugram, HR"): read only as written-out names. */
    private static final Set<String> INDIAN_STATE_CODES = Set.of("HR", "CH", "AR", "TR");

    private final SkillVocabulary vocabulary;

    public FallbackTagger(SkillVocabulary vocabulary) {
        this.vocabulary = vocabulary;
    }

    public PostingTags tag(Posting p, Instant now) {
        String title = p.title() == null ? "" : p.title();
        String location = p.locationRaw() == null ? "" : p.locationRaw();
        String description = p.descriptionText() == null ? "" : p.descriptionText();
        String text = title + "\n" + location + "\n" + description;

        Seniority seniority = seniority(title);
        // Issue #186: not the first "N years" anywhere ("founded 25 years ago", "a 4 year degree"), but the title's,
        // else what the description asks of the candidate.
        Years years = years(title);
        if (years.min() == null) {
            years = JobTagger.requiredYears(description);
        }
        Double min = years.min();
        Double max = years.max();
        boolean fresher = seniority == Seniority.INTERN || seniority == Seniority.NEW_GRAD
                || (min != null && min < 1.0) || FRESHER_TEXT.matcher(text).find();
        WorkMode mode = workMode(location + "\n" + title + "\n" + description);
        List<String> countries = countries(location);

        return new PostingTags(p.id(), role(title), seniority, min, max, fresher,
                employment(title, description, seniority), mode,
                mode == WorkMode.REMOTE ? remoteScope(location, description, countries) : RemoteScope.UNKNOWN,
                Cities.findIn(location), countries, vocabulary.findIn(title + "\n" + description, JobTagger.MAX_SKILLS),
                null, Tagger.FALLBACK, null, now);
    }

    record Years(Double min, Double max) {}

    /** The first experience range in the text, in years; both null if there is none. */
    static Years years(String text) {
        Matcher inYears = YEARS.matcher(text);
        Matcher fromMonths = MONTHS_TO_YEARS.matcher(text);
        Matcher fromFresher = FRESHER_TO_YEARS.matcher(text);
        boolean y = inYears.find();
        boolean m = fromMonths.find();
        if (fromFresher.find() && (!y || fromFresher.start() <= inYears.start())
                && (!m || fromFresher.start() <= fromMonths.start())) {
            return new Years(0.0, cappedYears(fromFresher.group(1)));
        }
        if (m && (!y || fromMonths.start() <= inYears.start())) {
            return new Years(Math.round(Integer.parseInt(fromMonths.group(1)) / 12.0 * 10) / 10.0,
                    cappedYears(fromMonths.group(2)));
        }
        if (y) {
            Double n = cappedYears(inYears.group(1));
            if (inYears.group(2) == null && isUpperBound(text, inYears.start(), inYears.end())) {
                return new Years(0.0, n);
            }
            return new Years(n, inYears.group(2) == null ? null : cappedYears(inYears.group(2)));
        }
        return new Years(null, null);
    }

    private static boolean isUpperBound(String text, int start, int end) {
        String before = text.substring(Math.max(0, start - 30), start);
        String after = text.substring(end, Math.min(text.length(), end + 30));
        return UPPER_BOUND_BEFORE.matcher(before).find() || UPPER_BOUND_AFTER.matcher(after).find();
    }

    private static Double cappedYears(String number) {
        return Math.min(30.0, Double.parseDouble(number));
    }

    /** The role a job title names, or {@code OTHER} for non-tech titles. Board discovery uses it too (issue #28). */
    public static RoleCategory role(String title) {
        for (Map.Entry<RoleCategory, Pattern> rule : ROLE_RULES.entrySet()) {
            if (rule.getValue().matcher(title).find()) {
                return rule.getKey();
            }
        }
        return RoleCategory.OTHER;
    }

    static Seniority seniority(String rawTitle) {
        // Issue #174: "Associate Product Manager" is junior and "Product Manager" unknown, not staff+ for "manager".
        String title = MANAGER_NOT_A_LEVEL.matcher(rawTitle).replaceAll("role");
        if (INTERN.matcher(title).find()) {
            return Seniority.INTERN;
        }
        if (NEW_GRAD.matcher(title).find()) {
            return Seniority.NEW_GRAD;
        }
        if (STAFF_PLUS.matcher(title).find()) {
            return Seniority.STAFF_PLUS;
        }
        if (SENIOR.matcher(title).find()) {
            return Seniority.SENIOR;
        }
        if (JUNIOR.matcher(title).find()) {
            return Seniority.JUNIOR;
        }
        return Seniority.UNKNOWN;
    }

    /** A contract job in the title: "Java Developer (Contract)", "Freelance Designer", "AI Tutor - Temporary". */
    private static final Pattern CONTRACT_TITLE = words("contract|contractor|contractual|freelance|freelancer|temporary");
    /**
     * A contract job in the description, as a phrase (issue #186): a lone "contract" is as often "API contracts",
     * "contract tests" or "a permanent contract".
     */
    private static final Pattern CONTRACT_TEXT = words("contract role|contract position|contract basis|contract job"
            + "|contract opportunity|contract-to-hire|contract to hire|contractual|fixed[- ]term|freelance|freelancer"
            + "|(?:\\d{1,2}|six|three|twelve)[- ]months? contract|contract (?:of|for) (?:\\d{1,2}|six|three|twelve) months?");

    private static EmploymentType employment(String title, String description, Seniority seniority) {
        String lower = (title + "\n" + description).toLowerCase(Locale.ROOT);
        if (seniority == Seniority.INTERN) {
            return EmploymentType.INTERNSHIP;
        }
        if (lower.contains("part-time") || lower.contains("part time")) {
            return EmploymentType.PART_TIME;
        }
        if (CONTRACT_TITLE.matcher(title).find() || CONTRACT_TEXT.matcher(description).find()) {
            return EmploymentType.CONTRACT;
        }
        if (lower.contains("full-time") || lower.contains("full time")) {
            return EmploymentType.FULL_TIME;
        }
        return EmploymentType.UNKNOWN;
    }

    private static WorkMode workMode(String text) {
        String lower = text.toLowerCase(Locale.ROOT);
        if (lower.contains("hybrid")) {
            return WorkMode.HYBRID;
        }
        if (words("remote|work from home|wfh").matcher(lower).find()) {
            return WorkMode.REMOTE;
        }
        if (words("on-site|onsite|in office|in-office").matcher(lower).find()) {
            return WorkMode.ONSITE;
        }
        return WorkMode.UNKNOWN;
    }

    /**
     * Single words are trusted only in the location field. Descriptions say "global" about the company all the
     * time ("a global leader in…"), so there only explicit phrases count. A location that names a place outside
     * India with no remote word of its own ("Seattle, WA") makes a "remote" found elsewhere mean remote around that
     * place: country scope with no country, which isn't open to India. Unknown scope would be (issue #116).
     */
    private static RemoteScope remoteScope(String location, String description, List<String> countries) {
        if (words("worldwide|anywhere|global").matcher(location).find()
                || words("work from anywhere|anywhere in the world|remote worldwide|worldwide remote").matcher(description).find()) {
            return RemoteScope.WORLDWIDE;
        }
        if (words("apac|asia|asia pacific|asia-pacific").matcher(location).find()) {
            return RemoteScope.REGION;
        }
        // Issue #186: a region without India ("Remote - EMEA") or countries without India ("Remote - US & Canada")
        // is remote around there. Country scope without India isn't open to India; unknown scope would be.
        if (words("emea|europe|americas|latam|north america|south america|africa|middle east|oceania")
                .matcher(location).find()) {
            return RemoteScope.COUNTRY;
        }
        if (countries.size() == 1 || (!countries.isEmpty() && !countries.contains("IN"))
                || (!location.isBlank() && !TagTriage.placeCouldFit(location))) {
            return RemoteScope.COUNTRY;
        }
        return RemoteScope.UNKNOWN;
    }

    private static List<String> countries(String location) {
        List<String> out = new ArrayList<>();
        String lower = location.toLowerCase(Locale.ROOT);
        COUNTRIES.forEach((name, code) -> {
            if (words(name).matcher(lower).find() && !out.contains(code)) {
                out.add(code);
            }
        });
        // Lever appends the ISO code ("Pune, IN · On-site"); Indian cities imply India.
        Matcher code = Pattern.compile("\\b([A-Z]{2})\\b").matcher(location);
        while (code.find()) {
            if (COUNTRIES.containsValue(code.group(1)) && !INDIAN_STATE_CODES.contains(code.group(1))
                    && !out.contains(code.group(1))) {
                out.add(code.group(1));
            }
        }
        if (!Cities.findIn(location).isEmpty() && !out.contains("IN")) {
            out.add("IN");
        }
        return out;
    }

    private static Pattern words(String alternatives) {
        return Pattern.compile("(?<![a-z0-9])(?:" + alternatives + ")(?![a-z0-9])", Pattern.CASE_INSENSITIVE);
    }
}
