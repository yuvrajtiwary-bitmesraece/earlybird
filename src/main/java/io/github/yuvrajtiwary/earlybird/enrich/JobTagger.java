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
import io.github.yuvrajtiwary.earlybird.sources.HtmlText;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * Tags up to 15 postings with one Gemini call (spec 3.7). Postings are sent as {@code p1..p15} rather than
 * UUIDs: short ids are cheaper and the model can't garble them. The answer is validated field by field; a
 * posting missing from it is simply absent from the result, and the caller retries or falls back.
 */
public class JobTagger {

    static final int MAX_BATCH = 15;
    static final int MAX_DESCRIPTION = 2500;
    static final int MAX_SKILLS = 12;
    private static final ZoneId INDIA = ZoneId.of("Asia/Kolkata");

    private final GeminiClient gemini;
    private final SkillVocabulary vocabulary;
    private final ObjectMapper mapper;
    private final Clock clock;
    private final String promptTemplate = Prompts.read("tagging-system.txt");

    public JobTagger(GeminiClient gemini, SkillVocabulary vocabulary, ObjectMapper mapper, Clock clock) {
        this.gemini = gemini;
        this.vocabulary = vocabulary;
        this.mapper = mapper;
        this.clock = clock;
    }

    /** Tags for the postings the model answered for, keyed by posting id. Throws {@link GeminiException}. */
    public Map<UUID, PostingTags> tag(List<Posting> postings) {
        if (postings.isEmpty()) {
            return Map.of();
        }
        if (postings.size() > MAX_BATCH) {
            throw new IllegalArgumentException("at most " + MAX_BATCH + " postings per call");
        }
        Map<String, Posting> byShortId = new LinkedHashMap<>();
        List<Map<String, Object>> input = new ArrayList<>();
        for (int i = 0; i < postings.size(); i++) {
            Posting p = postings.get(i);
            String id = "p" + (i + 1);
            byShortId.put(id, p);
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("id", id);
            item.put("title", p.title());
            item.put("company", p.company());
            item.put("location", p.locationRaw() == null ? "" : p.locationRaw());
            item.put("description", forModel(p.descriptionText()));
            input.add(item);
        }
        JsonNode answer = gemini.generateJson(new GeminiClient.Request(
                "tagging", systemInstruction(), mapper.writeValueAsString(input), schema()));

        Map<UUID, PostingTags> tags = new HashMap<>();
        Instant now = clock.instant();
        for (JsonNode item : answer.path("postings")) {
            Posting p = byShortId.get(item.path("id").asString(""));
            if (p != null && !tags.containsKey(p.id())) {
                tags.put(p.id(), toTags(item, p, now));
            }
        }
        return tags;
    }

    String systemInstruction() {
        return promptTemplate
                .replace("{today}", LocalDate.now(clock.withZone(INDIA)).toString())
                .replace("{vocabulary}", String.join(", ", vocabulary.canonicalNames()));
    }

    /**
     * What the model reads of a description: up to {@link #MAX_DESCRIPTION} characters. Requirements usually come
     * after the introduction, so when the text is longer, the sentences stating required experience from the rest
     * are kept, within the same budget (issue #50).
     */
    static String forModel(String description) {
        String text = description == null ? "" : description;
        if (text.length() <= MAX_DESCRIPTION) {
            return text;
        }
        int head = MAX_DESCRIPTION - REQUIREMENTS_ROOM;
        StringBuilder later = new StringBuilder();
        for (String sentence : experienceSentences(text.substring(head))) {
            if (later.length() + sentence.length() + 1 > REQUIREMENTS_ROOM - LATER_LABEL.length()) {
                break;
            }
            later.append(later.isEmpty() ? "" : " ").append(sentence);
        }
        return later.isEmpty()
                ? HtmlText.truncate(text, MAX_DESCRIPTION)
                : HtmlText.truncate(text, head) + LATER_LABEL + later;
    }

    static final int REQUIREMENTS_ROOM = 400;
    private static final String LATER_LABEL = "\n\nExperience asked for later in the posting: ";
    private static final Pattern SENTENCE_BREAK = Pattern.compile("(?<=[.!?])\\s+|\\n+|\\s*[•·▪◦\\uFFFD]\\s*|;\\s*");
    private static final Pattern EXPERIENCE = Pattern.compile("\\bexp(?:erience[ds]?|\\.)?\\b", Pattern.CASE_INSENSITIVE);
    /** Sentences about the company, not the candidate: "we have 20 years of experience serving clients". */
    private static final Pattern ABOUT_THE_COMPANY = Pattern.compile(
            "\\b(?:we|our|us|founded|company|clients|customers)\\b", Pattern.CASE_INSENSITIVE);

    /** Sentences that ask the candidate for a number of years of experience, in order. */
    static List<String> experienceSentences(String text) {
        List<String> found = new ArrayList<>();
        for (String part : SENTENCE_BREAK.split(text)) {
            String sentence = part.strip();
            if (!sentence.isEmpty() && sentence.length() <= 300 && EXPERIENCE.matcher(sentence).find()
                    && !ABOUT_THE_COMPANY.matcher(sentence).find()
                    && FallbackTagger.years(sentence).min() != null) {
                found.add(sentence);
            }
        }
        return found;
    }

    /** The years the first experience sentence asks for, or none: a check on the model (issue #50). */
    static FallbackTagger.Years statedExperience(String text) {
        if (text != null) {
            for (String sentence : experienceSentences(text)) {
                FallbackTagger.Years years = FallbackTagger.years(sentence);
                if (years.min() != null && years.min() <= 15) {
                    return years;
                }
            }
        }
        return new FallbackTagger.Years(null, null);
    }

    /** Years that aren't experience: "a 4 year degree", "2 years bond", "founded 25 years ago", "a 2-year programme". */
    private static final Pattern NOT_EXPERIENCE = Pattern.compile(
            "\\b(?:degree|bachelor'?s?|master'?s?|b\\.?tech|bond|ago|old|warranty|programmes?|programs?|course"
                    + "|anniversary|since|history|tenure|legacy)\\b",
            Pattern.CASE_INSENSITIVE);

    /**
     * The years a description asks of the candidate, for the keyword tagger (issue #186): an experience sentence
     * first, else the first other sentence with years that isn't about the company, a degree, a bond or an age.
     * Never the first "N years" anywhere: "With over 20 years serving clients" hid a "0-1 years" job.
     */
    static FallbackTagger.Years requiredYears(String text) {
        FallbackTagger.Years stated = statedExperience(text);
        if (stated.min() != null || text == null) {
            return stated;
        }
        for (String part : SENTENCE_BREAK.split(text)) {
            String sentence = part.strip();
            if (sentence.isEmpty() || sentence.length() > 300 || ABOUT_THE_COMPANY.matcher(sentence).find()
                    || NOT_EXPERIENCE.matcher(sentence).find()) {
                continue;
            }
            FallbackTagger.Years years = FallbackTagger.years(sentence);
            if (years.min() != null && years.min() <= 15) {
                return years;
            }
        }
        return new FallbackTagger.Years(null, null);
    }

    PostingTags toTags(JsonNode item, Posting p, Instant now) {
        Double min = years(item.path("min_years"));
        Double max = years(item.path("max_years"));
        boolean fresherFriendly = item.path("fresher_friendly").asBoolean(false);
        if (min == null && max == null) {
            // The model found no years, yet the posting states them: it missed them, or never saw them (issue #50).
            FallbackTagger.Years stated = statedExperience(p.descriptionText());
            min = stated.min();
            max = stated.max();
        } else if (min == null) {
            min = 0.0; // only a ceiling: "up to 2 years" is 0 to 2 (issue #205), not the text's "2 or more"
        }
        if (min != null && max != null && max < min) {
            max = null;
        }
        if (min != null && min >= 2) {
            fresherFriendly = false; // asking for two years or more isn't open to freshers, whatever the wording
        }
        List<String> skills = new ArrayList<>();
        item.path("skills").forEach(s -> skills.add(s.asString("")));
        List<String> cities = new ArrayList<>();
        item.path("cities").forEach(c -> {
            String raw = c.asString("");
            // Issue #186: "Bengaluru, Karnataka" or "Delhi NCR" name a city without being one; find it inside.
            List<String> named = Cities.canonical(raw).map(List::of).orElseGet(() -> Cities.findIn(raw));
            for (String city : named.isEmpty() ? List.of(Cities.normalize(raw)) : named) {
                if (!city.isBlank() && !cities.contains(city)) {
                    cities.add(city);
                }
            }
        });
        List<String> countries = new ArrayList<>();
        item.path("countries").forEach(c -> {
            String code = c.asString("").strip().toUpperCase(Locale.ROOT);
            if (code.matches("[A-Z]{2}") && !countries.contains(code)) {
                countries.add(code);
            }
        });
        String summary = item.path("summary").asString("").strip();
        return new PostingTags(p.id(),
                enumOr(RoleCategory.class, item.path("role_category"), RoleCategory.OTHER),
                enumOr(Seniority.class, item.path("seniority"), Seniority.UNKNOWN),
                min, max,
                fresherFriendly,
                enumOr(EmploymentType.class, item.path("employment_type"), EmploymentType.UNKNOWN),
                enumOr(WorkMode.class, item.path("work_mode"), WorkMode.UNKNOWN),
                enumOr(RemoteScope.class, item.path("remote_scope"), RemoteScope.UNKNOWN),
                cities.size() > 10 ? cities.subList(0, 10) : cities,
                countries,
                vocabulary.normalize(skills, MAX_SKILLS),
                summary.isEmpty() ? null : HtmlText.truncate(summary, 160),
                Tagger.GEMINI, gemini.model(), now);
    }

    private static Double years(JsonNode n) {
        return n.isNumber() ? Math.round(Math.clamp(n.asDouble(), 0.0, 30.0) * 10) / 10.0 : null;
    }

    private static <E extends Enum<E>> E enumOr(Class<E> type, JsonNode n, E fallback) {
        try {
            return Enum.valueOf(type, n.asString("").strip().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            return fallback;
        }
    }

    static Map<String, Object> schema() {
        Map<String, Object> props = new LinkedHashMap<>();
        props.put("id", Map.of("type", "STRING"));
        props.put("role_category", enumSchema(RoleCategory.class));
        props.put("seniority", enumSchema(Seniority.class));
        props.put("min_years", Map.of("type", "NUMBER", "nullable", true));
        props.put("max_years", Map.of("type", "NUMBER", "nullable", true));
        props.put("fresher_friendly", Map.of("type", "BOOLEAN"));
        props.put("employment_type", enumSchema(EmploymentType.class));
        props.put("work_mode", enumSchema(WorkMode.class));
        props.put("remote_scope", enumSchema(RemoteScope.class));
        props.put("cities", Map.of("type", "ARRAY", "items", Map.of("type", "STRING")));
        props.put("countries", Map.of("type", "ARRAY", "items", Map.of("type", "STRING")));
        props.put("skills", Map.of("type", "ARRAY", "items", Map.of("type", "STRING")));
        props.put("summary", Map.of("type", "STRING"));
        Map<String, Object> posting = Map.of("type", "OBJECT", "properties", props, "required", List.copyOf(props.keySet()));
        // No maxItems anywhere: with them, Gemini refused this schema in a real call ("too many states for
        // serving"; nested length limits multiply the constrained-decoding states). Batch size and the 12-skill
        // cap are enforced in Java instead.
        return Map.of("type", "OBJECT",
                "properties", Map.of("postings", Map.of("type", "ARRAY", "items", posting)),
                "required", List.of("postings"));
    }

    private static <E extends Enum<E>> Map<String, Object> enumSchema(Class<E> type) {
        return Map.of("type", "STRING", "enum",
                Arrays.stream(type.getEnumConstants()).map(e -> e.name().toLowerCase(Locale.ROOT)).toList());
    }
}
