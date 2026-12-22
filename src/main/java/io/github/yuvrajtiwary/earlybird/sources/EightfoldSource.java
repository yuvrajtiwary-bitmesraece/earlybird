package io.github.yuvrajtiwary.earlybird.sources;

import static io.github.yuvrajtiwary.earlybird.sources.JsonStream.text;

import io.github.yuvrajtiwary.earlybird.persistence.Source;
import io.github.yuvrajtiwary.earlybird.poller.CatchUp;
import io.github.yuvrajtiwary.earlybird.sources.SourceException.Kind;
import java.io.OutputStream;
import java.net.URI;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * Eightfold career sites (issue #118), starting with Microsoft's, one of the biggest SDE1 employers in India. The token
 * is the site's host, e.g. {@code apply.careers.microsoft.com}; the API's {@code domain} is the host's last two labels,
 * {@code microsoft.com}. The site's pages call a JSON API, which robots.txt allows ({@code /api/pcsx}):
 *
 * <ul>
 *   <li>{@code GET /api/pcsx/search?domain=D&query=&location=India&start=N&sort_by=timestamp}: 10 jobs, newest first,
 *       with the total count. About 5 KB gzipped.
 *   <li>{@code GET /api/pcsx/position_details?position_id=ID&domain=D&hl=en}: one job, with its description, every
 *       location and the employment type.
 * </ul>
 *
 * <p>Kept cheap like {@link WorkdaySource}: India only; a regular check reads pages until one holds a job posted over
 * {@link #RECENT} ago (usually two) and is partial, so it closes nothing; one full India list a day (IST) closes jobs,
 * and the board's etag column keeps {@code full:<day>}, since the API has no ETag; descriptions come one call per new
 * job.
 *
 * <p>A session first, like a browser: Microsoft's API answers 429 to a request without the site's session cookie (and
 * sets it), then 200 to every request with it. So before its first API call for a site, this source reads the site's
 * robots.txt, which is tiny, allowed and sets the cookie, and the client keeps it ({@link SourceHttp#withCookies()}).
 * After a 429 the next call starts a new session.
 */
public final class EightfoldSource implements JobSource {

    /** {@code {host}} is replaced by the token. */
    public static final String DEFAULT_BASE_URL = "https://{host}";

    /** The API's fixed page size: it ignores any other. */
    static final int PAGE_SIZE = 10;
    /**
     * A regular check stops at the page holding a job posted this long ago. Boards are checked at least every 30
     * minutes and the list is sorted by posting time, so a day leaves ample margin.
     */
    static final Duration RECENT = Duration.ofDays(1);
    static final int MAX_PAGES_RECENT = 3;
    /** 600 India jobs; Microsoft had 189 on 2026-12-02. */
    static final int MAX_PAGES_FULL = 60;
    static final String FULL_LIST_MARK = "full:";
    static final ZoneId IST = ZoneId.of("Asia/Kolkata");
    private static final Pattern POSITION_ID = Pattern.compile("[0-9]{1,20}");

    private final SourceHttp http;
    private final ObjectMapper mapper;
    private final String baseUrlTemplate;
    private final Clock clock;
    /** Hosts whose session cookie the client holds. */
    private final Set<String> sessions = ConcurrentHashMap.newKeySet();

    /** @param http a client that keeps cookies, see {@link SourceHttp#withCookies()} */
    public EightfoldSource(SourceHttp http, ObjectMapper mapper, String baseUrlTemplate, Clock clock) {
        if (!baseUrlTemplate.contains("{host}")) {
            throw new IllegalArgumentException("Eightfold base URL needs a {host} placeholder: " + baseUrlTemplate);
        }
        this.http = http;
        this.mapper = mapper;
        this.baseUrlTemplate = baseUrlTemplate.replaceAll("/+$", "");
        this.clock = clock;
    }

    @Override
    public Source source() {
        return Source.EIGHTFOLD;
    }

    /**
     * A board's site: its host, and the {@code domain} its API asks for. That's the host's last two labels
     * ({@code careers.qualcomm.com} asks for {@code qualcomm.com}), except on Eightfold's own hosting, where the
     * subdomain names the company ({@code vodafone.eightfold.ai} asks for {@code vodafone.com}, as its sitemap says;
     * issue #135).
     */
    record Site(String host, String domain) {

        static final String HOSTED = ".eightfold.ai";

        static Site of(String token) {
            if (token == null || !SeedBoards.DOMAIN.matcher(token).matches()) {
                throw new SourceException(Kind.NOT_FOUND, 0,
                        "invalid Eightfold token '" + token + "': expected the career site's host");
            }
            String[] labels = token.split("\\.");
            if (token.endsWith(HOSTED)) {
                if (labels.length != 3) {
                    throw new SourceException(Kind.NOT_FOUND, 0,
                            "invalid Eightfold token '" + token + "': expected <company>.eightfold.ai");
                }
                return new Site(token, labels[0] + ".com");
            }
            return new Site(token, labels[labels.length - 2] + "." + labels[labels.length - 1]);
        }
    }

    @Override
    public FetchResult fetch(String token, String etag, boolean withDescriptions) {
        Site site = Site.of(token);
        String base = base(site);
        startSession(base, site);
        Instant now = clock.instant();
        String today = FULL_LIST_MARK + LocalDate.ofInstant(now, IST);
        boolean full = !today.equals(etag);

        List<SourceJob> jobs = new ArrayList<>();
        int count = 0;
        boolean complete = false;
        int maxPages = full ? MAX_PAGES_FULL : MAX_PAGES_RECENT;
        for (int page = 0; page < maxPages; page++) {
            JsonNode data = search(base, site, page * PAGE_SIZE).path("data");
            if (page == 0) {
                count = data.path("count").asInt(0);
            }
            int listed = 0;
            Instant oldest = now;
            for (JsonNode position : data.path("positions")) {
                listed++;
                SourceJob job = job(position, base);
                if (job != null) {
                    jobs.add(job);
                    if (job.publishedAt() != null && job.publishedAt().isBefore(oldest)) {
                        oldest = job.publishedAt();
                    }
                }
            }
            // The end: a short page, or the count reached. Without a count, keep paging rather than call a cut list
            // whole.
            if (listed < PAGE_SIZE || (count > 0 && (page + 1) * PAGE_SIZE >= count)) {
                complete = true;
                break;
            }
            if (!full && oldest.isBefore(now.minus(RECENT))) {
                break;
            }
        }
        return new FetchResult.Jobs(jobs, full ? today : etag, complete);
    }

    /** Detail calls need only each job's id and link (issue #241). */
    @Override
    public boolean describesFromLinks() {
        return true;
    }

    /** One detail call per job without a description; a job that's gone by now is left out. */
    @Override
    public List<SourceJob> describe(String token, List<SourceJob> jobs) {
        Site site = Site.of(token);
        String base = base(site);
        List<SourceJob> described = new ArrayList<>(jobs.size());
        if (jobs.stream().anyMatch(job -> job.description() == null)) {
            startSession(base, site);
        }
        for (SourceJob job : jobs) {
            if (job.description() != null || !job.url().startsWith(base + "/careers/job/")) {
                described.add(job);
                continue;
            }
            if (!POSITION_ID.matcher(job.externalId()).matches()) {
                continue; // not an id this API knows; the job stays undescribed rather than failing the board
            }
            URI detail = URI.create(base + "/api/pcsx/position_details?position_id=" + job.externalId()
                    + "&domain=" + site.domain() + "&hl=en");
            JsonNode info;
            try {
                SourceHttp.Result<JsonNode> answer = call(site, detail);
                info = answer instanceof SourceHttp.Result.Ok<JsonNode>(JsonNode body, String ignored)
                        ? body.path("data") : null;
            } catch (SourceException e) {
                if (e.kind() == Kind.NOT_FOUND) {
                    continue; // closed between the list and now
                }
                throw e;
            }
            if (info == null || info.isMissingNode() || text(info, "name") == null) {
                continue;
            }
            String places = places(info.path("locations"));
            described.add(new SourceJob(job.externalId(), job.title(), job.url(),
                    places == null ? job.locationRaw() : places, job.departments(), job.publishedAt(),
                    description(info)));
        }
        return described;
    }

    private String base(Site site) {
        return baseUrlTemplate.replace("{host}", site.host());
    }

    /** Reads robots.txt once per site, which sets the session cookie its API wants. */
    private void startSession(String base, Site site) {
        if (sessions.add(site.host())) {
            try {
                http.get(URI.create(base + "/robots.txt"), null, in -> in.transferTo(OutputStream.nullOutputStream()));
            } catch (SourceException e) {
                sessions.remove(site.host());
                throw e;
            }
        }
    }

    /** An API call; a 429 means the session is gone, so the next call starts a new one. */
    private SourceHttp.Result<JsonNode> call(Site site, URI uri) {
        try {
            return http.get(uri, null, in -> mapper.readTree(in));
        } catch (SourceException e) {
            if (e.kind() == Kind.RATE_LIMITED) {
                sessions.remove(site.host());
            }
            throw e;
        }
    }

    private JsonNode search(String base, Site site, int start) {
        URI uri = URI.create(base + "/api/pcsx/search?domain=" + site.domain()
                + "&query=&location=India&start=" + start + "&sort_by=timestamp");
        return switch (call(site, uri)) {
            case SourceHttp.Result.Ok<JsonNode>(JsonNode body, String ignored) -> body;
            case SourceHttp.Result.NotModified<JsonNode> ignored ->
                    throw new SourceException(Kind.BAD_RESPONSE, 304, "304 without an ETag from " + site.host());
        };
    }

    private static SourceJob job(JsonNode position, String base) {
        String id = text(position, "id");
        String title = text(position, "name");
        String path = text(position, "positionUrl");
        if (id == null || title == null || path == null || !path.startsWith("/careers/job/")) {
            return null;
        }
        long posted = position.path("postedTs").asLong(0);
        String department = text(position, "department");
        String places = places(position.path("locations"));
        return new SourceJob(id, title.strip(), base + path, places == null ? "India" : places,
                department == null || department.isBlank() ? List.of() : List.of(department.strip()),
                posted > 0 ? Instant.ofEpochSecond(posted) : null, null);
    }

    /**
     * Every place the job names, e.g. "India, Karnataka, Bangalore / India, Telangana, Hyderabad", or null if none. The
     * list is filtered to India, so a place list that doesn't say so gets ", India", as on Workday.
     */
    static String places(JsonNode locations) {
        List<String> places = new ArrayList<>();
        for (JsonNode location : locations) {
            String place = location.asString("").strip();
            if (!place.isEmpty() && !places.contains(place)) {
                places.add(place);
            }
        }
        if (places.isEmpty()) {
            return null;
        }
        String joined = String.join(" / ", places);
        return CatchUp.isIndian(joined) ? joined : joined + ", India";
    }

    /** The employment type and work site first, when given, then the description as plain text. */
    private static String description(JsonNode info) {
        StringBuilder facts = new StringBuilder();
        String type = first(info.path("efcustomTextEmploymentType"));
        if (type != null) {
            facts.append("Employment type: ").append(type).append(". ");
        }
        String workSite = first(info.path("efcustomTextWorkSite"));
        if (workSite != null) {
            facts.append("Work site: ").append(workSite).append(". ");
        }
        String mode = text(info, "workLocationOption");
        if (mode != null && !mode.isBlank()) {
            facts.append("Work option: ").append(mode.strip().toLowerCase(Locale.ROOT)).append(". ");
        }
        String body = HtmlText.toPlainText(text(info, "jobDescription"));
        String head = facts.isEmpty() ? "" : facts.toString().strip() + "\n\n";
        return HtmlText.normalize(head + (body == null ? "" : body));
    }

    private static String first(JsonNode values) {
        for (JsonNode value : values) {
            String text = value.asString("").strip();
            if (!text.isEmpty()) {
                return text;
            }
        }
        return null;
    }
}
