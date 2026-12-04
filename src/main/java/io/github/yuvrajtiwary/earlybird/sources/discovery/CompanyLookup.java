package io.github.yuvrajtiwary.earlybird.sources.discovery;

import io.github.yuvrajtiwary.earlybird.persistence.Source;
import io.github.yuvrajtiwary.earlybird.sources.SeedBoards;
import io.github.yuvrajtiwary.earlybird.sources.SourceJob;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.jsoup.parser.Parser;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.ObjectReader;

/**
 * A discovered board's company name and website (issue #28). The name goes into alerts; the website's domain names
 * the company's logo card. Each platform publishes them differently, always on public pages:
 * <ul>
 *   <li><b>Greenhouse:</b> the board API's {@code name}. The domain comes from the job links when the company hosts its
 *       board on its own site.</li>
 *   <li><b>Ashby:</b> the board page's embedded {@code organization}: name, website, whether it's a demo board, and
 *       whether the company allows job indexing. Boards that are demos or opt out are skipped.</li>
 *   <li><b>Keka:</b> the portal's {@code careerportalinfo}: name and company website.</li>
 *   <li><b>Lever:</b> the board page's title. There's no website, so these companies get no logo card.</li>
 * </ul>
 */
public class CompanyLookup {

    /**
     * @param domain   the company's website domain (for its logo), or null if unknown
     * @param listable false when the platform says the board is a demo or mustn't be indexed
     */
    public record Company(String name, String domain, boolean listable) {}

    static final int MAX_BODY = 2_000_000;
    private static final Pattern TITLE = Pattern.compile("<title[^>]*>([^<]*)</title>", Pattern.CASE_INSENSITIVE);
    private static final Pattern LEGAL_FORM = Pattern.compile(
            "(?i)(?:,\\s*|\\s+)(?:private\\s+limited|pvt\\.?\\s+ltd\\.?|inc\\.?|llc|ltd\\.?|limited|gmbh)$");
    private static final Pattern UPPERCASE_WORD = Pattern.compile("(?<!\\p{L})\\p{Lu}+(?!\\p{L})");
    private static final String APP_DATA = "window.__appData";
    /** Hosts of job platforms and big sites: a job link there says nothing about the company's own website. */
    private static final List<String> NOT_COMPANY_SITES = List.of("greenhouse.io", "lever.co", "ashbyhq.com",
            "keka.com", "myworkdayjobs.com", "workable.com", "smartrecruiters.com", "bamboohr.com", "recruitee.com",
            "linkedin.com", "google.com", "notion.site", "notion.so", "github.io", "breezy.hr", "jobvite.com",
            "icims.com", "zohorecruit.com", "freshteam.com", "darwinbox.in", "teamtailor.com");
    private static final List<String> SITE_PREFIXES = List.of("www.", "careers.", "career.", "jobs.", "apply.",
            "join.", "work.", "hire.", "boards.");

    private final HttpClient http;
    private final String userAgent;
    private final ObjectMapper mapper;
    private final ObjectReader lenient;
    private final URI greenhouseApi;
    private final URI ashbyBoards;
    private final URI leverBoards;
    private final String kekaTemplate;

    public CompanyLookup(String userAgent, ObjectMapper mapper, URI greenhouseApi, URI ashbyBoards, URI leverBoards,
            String kekaTemplate) {
        this.http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10))
                .followRedirects(HttpClient.Redirect.NORMAL).build();
        this.userAgent = userAgent;
        this.mapper = mapper;
        this.lenient = mapper.readerFor(JsonNode.class).without(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
        this.greenhouseApi = greenhouseApi;
        this.ashbyBoards = ashbyBoards;
        this.leverBoards = leverBoards;
        this.kekaTemplate = kekaTemplate.replaceAll("/+$", "");
    }

    /** Empty when the platform doesn't say who the company is, or the page can't be read. */
    public Optional<Company> find(Source source, String token, List<SourceJob> jobs) {
        try {
            return switch (source) {
                case GREENHOUSE -> greenhouse(token, jobs);
                case ASHBY -> ashby(token);
                case KEKA -> keka(token);
                case LEVER -> lever(token);
                case WORKDAY -> Optional.empty(); // discovery doesn't harvest Workday sites (issue #110)
                case EIGHTFOLD -> Optional.empty(); // nor Eightfold sites (issue #118)
                case ORACLE -> Optional.empty(); // nor Oracle Recruiting Cloud sites (issue #150)
                case ZOHO -> Optional.empty(); // nor Zoho Recruit sites (issue #195)
            };
        } catch (IOException | JacksonException e) {
            return Optional.empty();
        }
    }

    private Optional<Company> greenhouse(String token, List<SourceJob> jobs) throws IOException {
        JsonNode board = mapper.readTree(get(resolve(greenhouseApi, "v1/boards/" + token)));
        String domain = jobs.stream().map(SourceJob::url).map(CompanyLookup::domainOf)
                .filter(d -> d != null).findFirst().orElse(null);
        return company(board.path("name").asString(""), domain, true);
    }

    private Optional<Company> ashby(String token) throws IOException {
        String page = get(resolve(ashbyBoards, token));
        int at = page.indexOf(APP_DATA);
        int start = at < 0 ? -1 : page.indexOf('{', at);
        if (start < 0) {
            return Optional.empty();
        }
        JsonNode organization = lenient.<JsonNode>readValue(page.substring(start)).path("organization");
        boolean listable = !organization.path("isDemoOrg").asBoolean(false)
                && organization.path("allowJobPostIndexing").asBoolean(true);
        return company(organization.path("name").asString(""),
                domainOf(organization.path("publicWebsite").asString(null)), listable);
    }

    private Optional<Company> keka(String token) throws IOException {
        URI uri = URI.create(kekaTemplate.replace("{tenant}", token) + "/careers/api/organization/default/careerportalinfo");
        JsonNode portal = mapper.readTree(get(uri));
        return company(portal.path("name").asString(""), domainOf(portal.path("companyWebsite").asString(null)), true);
    }

    private Optional<Company> lever(String token) throws IOException {
        Matcher title = TITLE.matcher(get(resolve(leverBoards, token)));
        return title.find() ? company(Parser.unescapeEntities(title.group(1), false), null, true) : Optional.empty();
    }

    private static Optional<Company> company(String rawName, String domain, boolean listable) {
        String name = normalizeName(rawName);
        if (name.isEmpty() || name.length() > 100) {
            return Optional.empty();
        }
        return Optional.of(new Company(name, domain, listable));
    }

    static String normalizeName(String rawName) {
        String name = rawName == null ? "" : rawName.replaceAll("\\s+", " ").strip();
        Matcher legalForm = LEGAL_FORM.matcher(name);
        if (legalForm.find()) {
            String withoutLegalForm = name.substring(0, legalForm.start()).strip();
            if (!withoutLegalForm.isEmpty()) {
                name = withoutLegalForm;
            }
        }

        if (name.codePoints().anyMatch(Character::isLetter) && name.equals(name.toUpperCase(Locale.ROOT))) {
            name = UPPERCASE_WORD.matcher(name).replaceAll(match -> {
                String word = match.group();
                int firstLetterLength = Character.charCount(word.codePointAt(0));
                return word.codePointCount(0, word.length()) <= 3
                        ? word
                        : word.substring(0, firstLetterLength)
                                + word.substring(firstLetterLength).toLowerCase(Locale.ROOT);
            });
        }
        return name;
    }

    /**
     * A company website's bare domain: {@code https://www.example.com/about} and {@code careers.example.com} both give
     * {@code example.com}. Job platforms and big shared sites give null, as do hosts the seed list wouldn't accept.
     */
    static String domainOf(String url) {
        if (url == null || url.isBlank()) {
            return null;
        }
        String withScheme = url.strip().contains("://") ? url.strip() : "https://" + url.strip();
        String host;
        try {
            host = URI.create(withScheme).getHost();
        } catch (IllegalArgumentException e) {
            return null;
        }
        if (host == null) {
            return null;
        }
        host = host.toLowerCase(Locale.ROOT);
        boolean stripped = true;
        while (stripped) {
            stripped = false;
            for (String prefix : SITE_PREFIXES) {
                if (host.startsWith(prefix) && host.substring(prefix.length()).contains(".")) {
                    host = host.substring(prefix.length());
                    stripped = true;
                }
            }
        }
        String bare = host;
        if (NOT_COMPANY_SITES.stream().anyMatch(s -> bare.equals(s) || bare.endsWith("." + s))) {
            return null;
        }
        return SeedBoards.DOMAIN.matcher(bare).matches() ? bare : null;
    }

    private static URI resolve(URI base, String path) {
        return URI.create(base.toString().replaceAll("/+$", "") + "/" + path);
    }

    private String get(URI uri) throws IOException {
        HttpRequest request = HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(20))
                .header("User-Agent", userAgent).GET().build();
        try {
            HttpResponse<InputStream> response = http.send(request, HttpResponse.BodyHandlers.ofInputStream());
            try (InputStream body = response.body()) {
                if (response.statusCode() != 200) {
                    throw new IOException("HTTP " + response.statusCode());
                }
                return new String(body.readNBytes(MAX_BODY), StandardCharsets.UTF_8);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("interrupted", e);
        }
    }
}
