package io.github.yuvrajtiwary.earlybird.sources;

import static io.github.yuvrajtiwary.earlybird.sources.JsonStream.text;

import io.github.yuvrajtiwary.earlybird.persistence.Source;
import io.github.yuvrajtiwary.earlybird.poller.CatchUp;
import io.github.yuvrajtiwary.earlybird.sources.SourceException.Kind;
import java.net.URI;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * Oracle Recruiting Cloud careers sites (issue #150): Oracle, Honeywell, American Express, Texas Instruments, Nokia,
 * BNY and more. The token is {@code {siteNumber}.{host}}, e.g. {@code CX_45001.eeho.fa.us2.oraclecloud.com}; only
 * {@code *.oraclecloud.com} hosts are read. The careers site's own pages call a public REST API:
 *
 * <ul>
 *   <li>{@code GET /hcmRestApi/resources/latest/recruitingCEJobRequisitions?onlyData=true&finder=findReqs;siteNumber=S,
 *       facetsList=LOCATIONS,limit=25,offset=N,selectedLocationsFacet=L,sortBy=POSTING_DATES_DESC}: 25 jobs, newest
 *       first, with the total and the location facets, where India has an id.
 *   <li>{@code GET /hcmRestApi/resources/latest/recruitingCEJobRequisitionDetails?expand=all&onlyData=true&finder=ById;
 *       Id="I",siteNumber=S}: one job, with its description; a closed job comes back with no items.
 * </ul>
 *
 * <p>Kept cheap like {@link WorkdaySource}: India only, by the location facet, cached per board; a regular check reads
 * pages until one holds a job posted {@value #RECENT_DAYS}+ days ago (usually one) and is partial, so it closes
 * nothing; a full India list every {@value #HOURS_PER_FULL_LIST} hours (IST) closes jobs, and the board's etag column
 * keeps {@code full:<day>/<part of the day>}, since the API has no ETag; descriptions come one call per new job.
 *
 * <p>Issue #224: many jobs go live dated days back (in December, 81 in two weeks, 2 to 37 days back), so they sort
 * below the newest page and only a full list finds them. Once a day, that was up to a day late; four times a day, it's
 * at most six hours, for a few more pages a day on the dozen sites with over 25 jobs in India.
 */
public final class OracleSource implements JobSource {

    /** {@code {host}} is replaced by the token's host. */
    public static final String DEFAULT_BASE_URL = "https://{host}";

    static final int PAGE_SIZE = 25;
    /** A regular check stops at the page holding a job posted this many days ago; postings are dated to the day. */
    static final int RECENT_DAYS = 2;
    static final int MAX_PAGES_RECENT = 3;
    /** 1,000 India jobs; Oracle had 452 on 2026-12-02. */
    static final int MAX_PAGES_FULL = 40;
    static final String FULL_LIST_MARK = "full:";
    /** A full list starts at 00:00, 06:00, 12:00 and 18:00 IST, at each board's first check from then. */
    static final int HOURS_PER_FULL_LIST = 6;
    static final ZoneId IST = ZoneId.of("Asia/Kolkata");
    private static final Pattern SITE = Pattern.compile("[A-Za-z0-9_]{1,40}");
    private static final Pattern ID = Pattern.compile("[0-9]{1,20}");
    private static final String LIST = "/hcmRestApi/resources/latest/recruitingCEJobRequisitions";
    private static final String DETAIL = "/hcmRestApi/resources/latest/recruitingCEJobRequisitionDetails";

    private final SourceHttp http;
    private final ObjectMapper mapper;
    private final String baseUrlTemplate;
    private final Clock clock;
    /** India's location facet id on each board, by token; 0 = the site has no jobs in India now. */
    private final Map<String, Long> indiaIds = new ConcurrentHashMap<>();

    public OracleSource(SourceHttp http, ObjectMapper mapper, String baseUrlTemplate, Clock clock) {
        if (!baseUrlTemplate.contains("{host}")) {
            throw new IllegalArgumentException("Oracle base URL needs a {host} placeholder: " + baseUrlTemplate);
        }
        this.http = http;
        this.mapper = mapper;
        this.baseUrlTemplate = baseUrlTemplate.replaceAll("/+$", "");
        this.clock = clock;
    }

    @Override
    public Source source() {
        return Source.ORACLE;
    }

    /** A board's site: its site number and its Oracle Cloud host. */
    record Site(String number, String host) {

        static Site of(String token) {
            int dot = token == null ? -1 : token.indexOf('.');
            String number = dot < 0 ? null : token.substring(0, dot);
            String host = dot < 0 ? null : token.substring(dot + 1);
            if (number == null || !SITE.matcher(number).matches() || !SeedBoards.DOMAIN.matcher(host).matches()
                    || !host.endsWith(".oraclecloud.com")) {
                throw new SourceException(Kind.NOT_FOUND, 0,
                        "invalid Oracle token '" + token + "': expected {siteNumber}.{host}.oraclecloud.com");
            }
            return new Site(number, host);
        }
    }

    @Override
    public FetchResult fetch(String token, String etag, boolean withDescriptions) {
        Site site = Site.of(token);
        String base = base(site);
        Instant now = clock.instant();
        String part = fullListMark(now);
        boolean full = !part.equals(etag);
        String nextEtag = full ? part : etag;

        Long india = full ? null : indiaIds.get(token);
        if (india == null) {
            india = indiaId(page(base, site, 0, 0).path("items").path(0).path("locationsFacet"));
            // Not remembered when there's no India (as for Workday): one odd answer replayed three times would pass
            // the guard on a sudden empty list and close every job.
            if (india == 0) {
                indiaIds.remove(token);
            } else {
                indiaIds.put(token, india);
            }
        }
        if (india == 0) {
            return new FetchResult.Jobs(List.of(), nextEtag, true);
        }

        LocalDate stopBefore = LocalDate.ofInstant(now, IST).minusDays(RECENT_DAYS - 1);
        List<SourceJob> jobs = new ArrayList<>();
        int total = 0;
        boolean complete = false;
        int maxPages = full ? MAX_PAGES_FULL : MAX_PAGES_RECENT;
        for (int page = 0; page < maxPages; page++) {
            JsonNode items = page(base, site, india, page * PAGE_SIZE).path("items").path(0);
            if (page == 0) {
                total = items.path("TotalJobsCount").asInt(0);
            }
            int listed = 0;
            boolean reachedOld = false;
            for (JsonNode requisition : items.path("requisitionList")) {
                listed++;
                SourceJob job = job(requisition, base, site);
                if (job != null) {
                    jobs.add(job);
                }
                LocalDate posted = postedDate(text(requisition, "PostedDate"));
                if (posted != null && posted.isBefore(stopBefore)) {
                    reachedOld = true;
                }
            }
            // The end: a short page, or the total reached. Without a total, keep paging rather than call a cut
            // list whole.
            if (listed < PAGE_SIZE || (total > 0 && (page + 1) * PAGE_SIZE >= total)) {
                complete = true;
                break;
            }
            if (!full && reachedOld) {
                break;
            }
        }
        return new FetchResult.Jobs(jobs, nextEtag, complete);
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
        String jobPrefix = base + "/hcmUI/CandidateExperience/en/sites/" + site.number() + "/job/";
        List<SourceJob> described = new ArrayList<>(jobs.size());
        for (SourceJob job : jobs) {
            if (job.description() != null || !job.url().startsWith(jobPrefix)) {
                described.add(job);
                continue;
            }
            if (!ID.matcher(job.externalId()).matches()) {
                continue; // not an id this API knows; the job stays undescribed rather than failing the board
            }
            URI detail = URI.create(base + DETAIL + "?expand=all&onlyData=true&finder=ById;Id=%22" + job.externalId()
                    + "%22,siteNumber=" + site.number());
            JsonNode info;
            try {
                SourceHttp.Result<JsonNode> answer = http.get(detail, null, in -> mapper.readTree(in));
                info = answer instanceof SourceHttp.Result.Ok<JsonNode>(JsonNode body, String ignored)
                        ? body.path("items").path(0) : null;
            } catch (SourceException e) {
                if (e.kind() == Kind.NOT_FOUND) {
                    continue; // closed between the list and now
                }
                throw e;
            }
            if (info == null || info.isMissingNode() || text(info, "Title") == null) {
                continue; // no items: closed
            }
            String places = places(text(info, "PrimaryLocation"), info.path("secondaryLocations"));
            Instant posted = postedAt(text(info, "ExternalPostedStartDate"));
            described.add(new SourceJob(job.externalId(), job.title(), job.url(),
                    places == null ? job.locationRaw() : places, job.departments(),
                    posted == null ? job.publishedAt() : posted, description(info)));
        }
        return described;
    }

    /** "full:2026-12-02/2": the part of the IST day a full list was read in, 0 to 3 from midnight. */
    static String fullListMark(Instant now) {
        ZonedDateTime ist = now.atZone(IST);
        return FULL_LIST_MARK + ist.toLocalDate() + "/" + ist.getHour() / HOURS_PER_FULL_LIST;
    }

    private String base(Site site) {
        return baseUrlTemplate.replace("{host}", site.host());
    }

    /** A page of jobs, filtered to India's location id when given (0 = no filter, to read the facets). */
    private JsonNode page(String base, Site site, long india, int offset) {
        URI uri = URI.create(base + LIST + "?onlyData=true&expand=requisitionList.secondaryLocations"
                + "&finder=findReqs;siteNumber=" + site.number() + ",facetsList=LOCATIONS,limit=" + PAGE_SIZE
                + ",offset=" + offset + (india > 0 ? ",selectedLocationsFacet=" + india : "")
                + ",sortBy=POSTING_DATES_DESC");
        return switch (http.get(uri, null, in -> mapper.readTree(in))) {
            case SourceHttp.Result.Ok<JsonNode>(JsonNode body, String ignored) -> body;
            case SourceHttp.Result.NotModified<JsonNode> ignored ->
                    throw new SourceException(Kind.BAD_RESPONSE, 304, "304 without an ETag from " + site.host());
        };
    }

    /** The id of the country facet named India, or 0 if the site lists no jobs there now. */
    static long indiaId(JsonNode locationsFacet) {
        for (JsonNode location : locationsFacet) {
            if ("india".equalsIgnoreCase(String.valueOf(text(location, "Name")).strip())) {
                return location.path("Id").asLong(0);
            }
        }
        return 0;
    }

    private static SourceJob job(JsonNode requisition, String base, Site site) {
        String id = text(requisition, "Id");
        String title = text(requisition, "Title");
        if (id == null || title == null || !ID.matcher(id).matches()) {
            return null;
        }
        String places = places(text(requisition, "PrimaryLocation"), requisition.path("secondaryLocations"));
        LocalDate posted = postedDate(text(requisition, "PostedDate"));
        return new SourceJob(id, title.strip(), base + "/hcmUI/CandidateExperience/en/sites/" + site.number() + "/job/"
                + id, places == null ? "India" : places, List.of(),
                posted == null ? null : posted.atStartOfDay(IST).toInstant(), null);
    }

    /**
     * The primary place, then the others, e.g. "BENGALURU, KARNATAKA, India / HYDERABAD, TELANGANA, India", or null if
     * none. The list is filtered to India, so a place list that doesn't say so gets ", India".
     */
    static String places(String primary, JsonNode secondary) {
        List<String> places = new ArrayList<>();
        if (primary != null && !primary.isBlank()) {
            places.add(primary.strip());
        }
        for (JsonNode location : secondary) {
            String place = text(location, "Name");
            if (place != null && !place.isBlank() && !places.contains(place.strip())) {
                places.add(place.strip());
            }
        }
        if (places.isEmpty()) {
            return null;
        }
        String joined = String.join(" / ", places);
        return CatchUp.isIndian(joined) ? joined : joined + ", India";
    }

    /** "2026-12-02", the day a job was posted, or null. */
    static LocalDate postedDate(String date) {
        try {
            return date == null ? null : LocalDate.parse(date.strip());
        } catch (DateTimeParseException e) {
            return null;
        }
    }

    /** "2026-12-02T07:12:44+00:00", or null. */
    private static Instant postedAt(String timestamp) {
        try {
            return timestamp == null ? null : OffsetDateTime.parse(timestamp.strip()).toInstant();
        } catch (DateTimeParseException e) {
            return null;
        }
    }

    /** The description, responsibilities and qualifications, as plain text. */
    private static String description(JsonNode info) {
        StringBuilder text = new StringBuilder();
        for (String field : List.of("ExternalDescriptionStr", "ExternalResponsibilitiesStr",
                "ExternalQualificationsStr")) {
            String part = HtmlText.toPlainText(text(info, field));
            if (part != null && !part.isBlank()) {
                text.append(text.isEmpty() ? "" : "\n\n").append(part.strip());
            }
        }
        String type = text(info, "JobSchedule");
        String head = type == null || type.isBlank() ? "" : "Schedule: " + type.strip().toLowerCase(Locale.ROOT)
                + ".\n\n";
        return HtmlText.normalize(head + text);
    }
}
