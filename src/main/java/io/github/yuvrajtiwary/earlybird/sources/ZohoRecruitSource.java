package io.github.yuvrajtiwary.earlybird.sources;

import static io.github.yuvrajtiwary.earlybird.sources.JsonStream.text;

import io.github.yuvrajtiwary.earlybird.persistence.Source;
import io.github.yuvrajtiwary.earlybird.sources.SourceException.Kind;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.jsoup.parser.Parser;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * Zoho Recruit careers sites (issue #195): {@code GET https://{host}/jobs/Careers}, where the host is the company's
 * {@code {name}.zohorecruit.in} or {@code .com}. Many Indian IT and product companies hire through it. The page
 * carries every published job, description included, as a JSON array HTML-escaped into
 * {@code <input type="hidden" value="..." id="jobs">}, so one request reads the whole board.
 *
 * <p>Zoho's robots.txt allows only {@code /jobs/*} and a few portal paths, so nothing else is requested. The page
 * has no ETag and is about 2 MB, mostly inline script (gzip makes it 360–500 KB), so Zoho boards are checked at
 * most every 15 minutes ({@link Source#checkIntervalSeconds()}). Jobs are dated only to the day
 * ({@code Date_Opened}), and each board shows its own choice of fields, so every field but the id and title is
 * optional.
 */
public final class ZohoRecruitSource implements JobSource {

    /** {@code {host}} is replaced by the board token, the careers site's host. */
    public static final String DEFAULT_BASE_URL = "https://{host}";

    /** The careers site's own host: a Zoho Recruit subdomain in one of its data centres. */
    static final Pattern HOST = Pattern.compile("[a-z0-9][a-z0-9-]{0,62}\\.zohorecruit\\.(?:in|com|eu|com\\.au|jp)");
    /**
     * An input tag with its attributes, each quoted value read whole: HTML lets a quoted value hold a raw {@code >},
     * and real lists do ({@code "City":"India > Bangalore Urban"}). Possessive, so a long value is read in one pass.
     */
    private static final Pattern INPUT = Pattern.compile(
            "<input\\b((?:\\s++[^\\s=>\"'/]++(?:\\s*+=\\s*+(?:\"[^\"]*+\"|'[^']*+'|[^\\s>\"']++))?+)*+)\\s*+/?>",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern ATTRIBUTE = Pattern.compile(
            "([^\\s=>\"'/]++)(?:\\s*+=\\s*+(?:\"([^\"]*+)\"|'([^']*+)'|([^\\s>\"']++)))?+");
    private static final Pattern NOT_SLUG = Pattern.compile("[^A-Za-z0-9]+");
    /** Values some boards put in a place field to mean "none": ".", "NA", "-". */
    private static final Pattern NO_PLACE = Pattern.compile("[^\\p{L}]*|(?i)n/?a|none|null|nil");
    private static final ZoneId IST = ZoneId.of("Asia/Kolkata");

    private final SourceHttp http;
    private final ObjectMapper mapper;
    private final String baseUrlTemplate;

    public ZohoRecruitSource(SourceHttp http, ObjectMapper mapper, String baseUrlTemplate) {
        if (!baseUrlTemplate.contains("{host}")) {
            throw new IllegalArgumentException("Zoho Recruit base URL needs a {host} placeholder: " + baseUrlTemplate);
        }
        this.http = http;
        this.mapper = mapper;
        this.baseUrlTemplate = baseUrlTemplate.replaceAll("/+$", "");
    }

    @Override
    public Source source() {
        return Source.ZOHO;
    }

    @Override
    public FetchResult fetch(String token, String etag, boolean withDescriptions) {
        if (token == null || !HOST.matcher(token).matches()) {
            throw new SourceException(Kind.NOT_FOUND, 0,
                    "invalid Zoho Recruit token '" + token + "': expected {name}.zohorecruit.in or .com");
        }
        String base = baseUrlTemplate.replace("{host}", token);
        // Job links point at the real site, whatever base URL tests use.
        String site = "https://" + token;
        SourceHttp.Result<List<SourceJob>> result = http.get(URI.create(base + "/jobs/Careers"), null,
                body -> parse(new String(body.readAllBytes(), StandardCharsets.UTF_8), site));
        return switch (result) {
            case SourceHttp.Result.NotModified<List<SourceJob>> ignored -> new FetchResult.NotModified(); // never sent
            case SourceHttp.Result.Ok<List<SourceJob>>(List<SourceJob> jobs, String ignored) -> new FetchResult.Jobs(jobs, null);
        };
    }

    /**
     * The jobs in a careers page. A page without the jobs list (a portal switched off, or redesigned) is a bad
     * response, not a network error worth retrying; unreadable JSON is one too. Filled or withdrawn jobs can stay on
     * the page with {@code "Publish":false}; those are closed, so they are left out.
     */
    List<SourceJob> parse(String page, String site) {
        String list = jobsList(page);
        if (list == null) {
            throw new SourceException(Kind.BAD_RESPONSE, 200, "no jobs list on the careers page");
        }
        JsonNode array = mapper.readTree(Parser.unescapeEntities(list, true));
        if (!array.isArray()) {
            throw new SourceException(Kind.BAD_RESPONSE, 200, "the careers page's jobs list isn't an array");
        }
        List<SourceJob> jobs = new ArrayList<>();
        for (JsonNode job : array) {
            String id = text(job, "id");
            String title = title(text(job, "Posting_Title") != null ? text(job, "Posting_Title")
                    : text(job, "Job_Opening_Name"));
            if (id == null || id.isBlank() || title.isBlank() || "false".equalsIgnoreCase(text(job, "Publish"))) {
                continue;
            }
            jobs.add(new SourceJob(id.strip(), title, url(site, id.strip(), title), location(job), List.of(),
                    openedOn(text(job, "Date_Opened")), description(job)));
        }
        return jobs;
    }

    /** The value of the {@code <input id="jobs">} element, still HTML-escaped; null if the page has none. */
    static String jobsList(String page) {
        Matcher input = INPUT.matcher(page);
        while (input.find()) {
            String id = null;
            String value = null;
            Matcher attribute = ATTRIBUTE.matcher(input.group(1));
            while (attribute.find()) {
                String text = attribute.group(2) != null ? attribute.group(2)
                        : attribute.group(3) != null ? attribute.group(3) : attribute.group(4);
                switch (attribute.group(1).toLowerCase(Locale.ROOT)) {
                    case "id" -> id = text;
                    case "value" -> value = text;
                    default -> { }
                }
            }
            if ("jobs".equals(id) && value != null) {
                return value;
            }
        }
        return null;
    }

    /** Some titles arrive escaped twice ({@code R&amp;D}) or with non-breaking spaces. */
    private static String title(String raw) {
        if (raw == null) {
            return "";
        }
        String title = raw.indexOf('&') >= 0 ? Parser.unescapeEntities(raw, false) : raw;
        return title.replace(' ', ' ').strip();
    }

    /** The job's own page, e.g. {@code https://acme.zohorecruit.in/jobs/Careers/1234/Software-Engineer}. */
    static String url(String site, String id, String title) {
        String slug = NOT_SLUG.matcher(title.strip()).replaceAll("-").replaceAll("^-+|-+$", "");
        return site + "/jobs/Careers/" + id + (slug.isEmpty() ? "" : "/" + slug) + "?source=CareerSite";
    }

    /**
     * "Bengaluru, Karnataka, India · Remote": the city and state as one place, any further cities the job lists in
     * {@code Job_Location}, then the country and work mode. Placeholders such as "." or "NA" are no place.
     */
    static String location(JsonNode job) {
        List<String> cityAndState = new ArrayList<>();
        for (String field : List.of("City", "State")) {
            String part = place(text(job, field));
            if (part != null && cityAndState.stream().noneMatch(p -> p.equalsIgnoreCase(part))) {
                cityAndState.add(part);
            }
        }
        List<String> places = new ArrayList<>();
        if (!cityAndState.isEmpty()) {
            places.add(String.join(", ", cityAndState));
        }
        JsonNode more = job.path("Job_Location");
        for (JsonNode city : more.isArray() ? more : List.of(more)) {
            String name = city.isString() ? place(city.asString()) : null;
            if (name != null && places.stream()
                    .noneMatch(p -> p.toLowerCase(Locale.ROOT).contains(name.toLowerCase(Locale.ROOT)))) {
                places.add(name);
            }
        }
        boolean remote = "true".equalsIgnoreCase(text(job, "Remote_Job")); // a boolean, or "true" as text
        return SourceJob.formatLocation(places, place(text(job, "Country")), remote ? "remote" : null);
    }

    private static String place(String value) {
        return value == null || NO_PLACE.matcher(value.strip()).matches() ? null : value.strip();
    }

    /** "2026-12-02", the day the job was opened, as the start of that day in India; null if missing or unreadable. */
    static Instant openedOn(String date) {
        if (date == null || date.isBlank()) {
            return null;
        }
        try {
            return LocalDate.parse(date.strip()).atStartOfDay(IST).toInstant();
        } catch (DateTimeParseException e) {
            return null;
        }
    }

    /** The experience and job type when given (the clearest level and employment signals), then the description. */
    private static String description(JsonNode job) {
        StringBuilder text = new StringBuilder();
        String experience = text(job, "Work_Experience");
        if (experience != null && !experience.isBlank()) {
            text.append("Experience required: ").append(experience.strip())
                    .append(experience.toLowerCase(Locale.ROOT).contains("year")
                            || experience.toLowerCase(Locale.ROOT).contains("fresher") ? "" : " years")
                    .append(".\n");
        }
        String type = text(job, "Job_Type");
        if (type != null && !type.isBlank()) {
            text.append("Job type: ").append(type.strip()).append(".\n");
        }
        String body = HtmlText.toPlainText(text(job, "Job_Description"));
        if (body != null && !body.isBlank()) {
            text.append(text.isEmpty() ? "" : "\n").append(body);
        }
        // Empty, not null: a job stored without a description is never tagged, so it would never reach anyone, and Zoho
        // has nothing more to fetch (issue #201). The tagger reads the title.
        return text.isEmpty() ? "" : HtmlText.normalize(text.toString());
    }
}
