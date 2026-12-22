package io.github.yuvrajtiwary.earlybird.sources;

import static io.github.yuvrajtiwary.earlybird.sources.JsonStream.text;

import io.github.yuvrajtiwary.earlybird.persistence.Source;
import io.github.yuvrajtiwary.earlybird.poller.CatchUp;
import io.github.yuvrajtiwary.earlybird.sources.SourceException.Kind;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.CRC32;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * Workday career sites (issue #110), where MNCs and their India tech centres post most SDE1 and fresher roles. The
 * token is {@code {tenant}.{wdN}.{site}}, e.g. {@code nvidia.wd5.NVIDIAExternalCareerSite} for
 * {@code https://nvidia.wd5.myworkdayjobs.com/NVIDIAExternalCareerSite}. The site's pages call a JSON API, which is
 * what's read here, and its robots.txt allows the site:
 *
 * <ul>
 *   <li>{@code POST /wday/cxs/{tenant}/{site}/jobs} with {@code {"appliedFacets":{},"limit":20,"offset":0,
 *       "searchText":""}}: 20 jobs, newest first. Only the first page carries the total and the facets.
 *   <li>{@code GET /wday/cxs/{tenant}/{site}{externalPath}}: one job, with its description, every location and
 *       its posting date.
 * </ul>
 *
 * <p>Kept cheap for Render's outbound allowance:
 * <ul>
 *   <li><b>India only.</b> The facets name India, as a country value or as locations, and every list call applies
 *       that filter. Its ids are cached per board and refreshed with each full list.
 *   <li><b>A regular check reads only the newest jobs</b>: pages until one holds a job posted
 *       {@value #RECENT_DAYS}+ days ago, usually one page of about 2 KB gzipped. It says the list is partial, so
 *       nothing is closed from it.
 *   <li><b>One full India list a day</b>, and on a board's first check, of at most {@value #MAX_PAGES_FULL}
 *       pages, which notices closed jobs. Workday has no ETag, so the board's etag column keeps
 *       {@code full:<day>} to remember it. Each board's day starts at its own minute of the IST day (issue #155),
 *       so the boards' full lists are spread over 24 hours, not all due at midnight IST; see {@link #fullListDay}.
 *   <li><b>Descriptions</b> come one detail call per new job, about 3 KB, never for the whole list.
 * </ul>
 *
 * <p>Polite to Workday as a whole (issues #120, #124). Workday limits a client across all its sites and data centres.
 * On 2026-12-02 it answered 429 to wd1, wd3, wd5 and wd108 in the same minute, and to a site called twice an hour. So
 * every call, to any site, waits for one shared slot, at most one every {@link #GAP}, slower after 429s (up to
 * {@link #MAX_GAP}, easing back as calls are answered; issue #226). After a 429, Workday gets no
 * calls for {@link #PAUSE}. The pause doubles while 429s keep coming, up to {@link #MAX_PAUSE} (a longer Retry-After
 * is honoured up to the same cap), and the next answered call resets it. A call due during the pause isn't sent: it
 * fails with {@link Kind#DEFERRED}, and its board simply waits for the pause to end. Only the 429 itself counts as a
 * failed check.
 *
 * <p>Work done before a 429 is kept (issue #226). A board's full list that a 429 or a pause cuts short comes back as a
 * partial list of the pages read, and the board's next check goes on from there instead of starting again (after
 * reading page 0 again for the total as it is then, and from one page back, since jobs posted or closed in between
 * move the rest of the list; issue #241); describing stops at a 429 and keeps the jobs already described. Before, big
 * sites (Hitachi, JLL, Micron, Amgen with 300 to 800 India jobs) read 15 to 40 pages, got a 429 partway, kept nothing,
 * and tried the same pages again at the next check, for days, pausing every Workday site each time and heading for the
 * 20 failures that turn a board off.
 */
public final class WorkdaySource implements JobSource {

    private static final Logger log = LoggerFactory.getLogger(WorkdaySource.class);

    /** {@code {host}} is replaced by the token's {@code {tenant}.{wdN}}. */
    public static final String DEFAULT_BASE_URL = "https://{host}.myworkdayjobs.com";

    static final int PAGE_SIZE = 20;
    /**
     * A regular check stops at the page holding a job posted this many days ago or more. Boards are checked at
     * least every 45 minutes, so anything new since the last check is "Posted Today" or, across midnight,
     * "Posted Yesterday"; 2 leaves a day's margin for the site's own time zone.
     */
    static final int RECENT_DAYS = 2;
    /** Busy sites post dozens a day; past this, the day's full list picks up the rest. */
    static final int MAX_PAGES_RECENT = 3;
    static final int MAX_PAGES_FULL = 50;
    static final String FULL_LIST_MARK = "full:";
    static final ZoneId IST = ZoneId.of("Asia/Kolkata");
    private static final int MINUTES_PER_DAY = 24 * 60;
    /** The least time between two Workday calls, to any site. */
    static final Duration GAP = Duration.ofSeconds(1);
    /**
     * Issue #226: each 429 doubles the time between calls, up to this. On 2026-12-22 Workday answered 429 about once
     * a tick, to whichever site came next (FedEx, Barclays, a site with 2 jobs...), some 20 calls into each burst at
     * one a second, and the pause after it stopped every Workday board for most of the tick.
     */
    static final Duration MAX_GAP = Duration.ofSeconds(4);
    /** After this many answered calls in a row, the time between calls eases back by a quarter, to {@link #GAP}. */
    static final int EASE_AFTER = 100;
    /** No calls this long after a 429; doubled for each further 429 in a row. */
    static final Duration PAUSE = Duration.ofMinutes(2);
    static final Duration MAX_PAUSE = Duration.ofMinutes(10);

    private static final Pattern TOKEN = Pattern.compile("([a-z0-9][a-z0-9-]*)\\.(wd\\d{1,3})\\.([A-Za-z0-9][A-Za-z0-9_-]*)");
    private static final Pattern DAYS_AGO = Pattern.compile("(\\d+)\\+?\\s+days?\\s+ago", Pattern.CASE_INSENSITIVE);
    private static final Pattern SEVERAL_PLACES = Pattern.compile("\\d+\\s+locations?", Pattern.CASE_INSENSITIVE);

    private final SourceHttp http;
    private final ObjectMapper mapper;
    private final String baseUrlTemplate;
    private final Clock clock;
    private final Duration gap;
    /** The India filter of each board, by token: facet parameter to value ids. Empty = no jobs in India now. */
    private final Map<String, Map<String, List<String>>> indiaFilters = new ConcurrentHashMap<>();
    /** Full lists cut short, by token, until they're finished or their day is over (issue #226). */
    private final Map<String, Unfinished> unfinished = new ConcurrentHashMap<>();
    /** Guards the fields below, which every site shares (issue #124). */
    private final Object gate = new Object();
    /** System.nanoTime() of the next free slot. */
    private long nextSlot = Long.MIN_VALUE;
    private Instant pausedUntil = Instant.MIN;
    /** 429s since the last answered call. */
    private int strikes;
    /** The time between calls now, in nanoseconds: {@link #gap}, more after 429s (issue #226). */
    private long pace;
    /** Calls answered since the pace last changed. */
    private int answeredInRow;

    public WorkdaySource(SourceHttp http, ObjectMapper mapper, String baseUrlTemplate, Clock clock) {
        this(http, mapper, baseUrlTemplate, clock, GAP);
    }

    /** @param gap the least time between two Workday calls; tests use zero */
    WorkdaySource(SourceHttp http, ObjectMapper mapper, String baseUrlTemplate, Clock clock, Duration gap) {
        if (!baseUrlTemplate.contains("{host}")) {
            throw new IllegalArgumentException("Workday base URL needs a {host} placeholder: " + baseUrlTemplate);
        }
        this.http = http;
        this.mapper = mapper;
        this.baseUrlTemplate = baseUrlTemplate.replaceAll("/+$", "");
        this.clock = clock;
        this.gap = gap;
        this.pace = gap.toNanos();
    }

    @Override
    public Source source() {
        return Source.WORKDAY;
    }

    /** The time between Workday calls now. */
    Duration currentGap() {
        synchronized (gate) {
            return Duration.ofNanos(pace);
        }
    }

    /** A board's site, from its token. */
    record Site(String tenant, String host, String name) {

        static Site of(String token) {
            Matcher m = TOKEN.matcher(token == null ? "" : token);
            if (!m.matches()) {
                throw new SourceException(Kind.NOT_FOUND, 0,
                        "invalid Workday token '" + token + "': expected {tenant}.{wdN}.{site}");
            }
            return new Site(m.group(1), m.group(1) + "." + m.group(2), m.group(3));
        }
    }

    @Override
    public FetchResult fetch(String token, String etag, boolean withDescriptions) {
        Site site = Site.of(token);
        String base = base(site);
        URI list = URI.create(base + "/wday/cxs/" + site.tenant() + "/" + site.name() + "/jobs");
        Instant now = clock.instant();
        LocalDate day = fullListDay(token, now);
        boolean full = fullListDue(etag, day);
        // A board's first list (no etag) is never split: what it leaves out would come back later as new jobs.
        boolean resumable = full && etag != null;
        Unfinished resumed = resumable ? unfinished.get(token) : null;
        if (resumed != null && !resumed.day().equals(day)) {
            resumed = null; // yesterday's: the new day's list starts again
        }
        unfinished.remove(token);

        Map<String, List<String>> india = resumed != null ? resumed.india() : full ? null : indiaFilters.get(token);
        if (india == null) {
            india = indiaFilter(page(list, Map.of(), 0).path("facets"));
            // A site with no India jobs is asked again at each check, never answered from memory: replaying one odd
            // facets answer would pass the 3-times guard on a sudden empty list and close every job the board has.
            if (india.isEmpty()) {
                indiaFilters.remove(token);
            } else {
                indiaFilters.put(token, india);
            }
        }
        String nextEtag = full ? FULL_LIST_MARK + day : etag;
        if (india.isEmpty()) {
            return new FetchResult.Jobs(List.of(), nextEtag, true);
        }

        List<SourceJob> jobs = resumed == null ? new ArrayList<>() : new ArrayList<>(resumed.jobs());
        Set<String> ids = new HashSet<>();
        jobs.forEach(j -> ids.add(j.externalId()));
        int total = 0;
        boolean complete = false;
        int maxPages = full ? MAX_PAGES_FULL : MAX_PAGES_RECENT;
        int pagesRead = 0;
        // Issue #241: the list has moved since it was cut. Jobs posted since push the oldest past the total the first
        // page gave then, and jobs closed since pull later ones up into pages already read, so going on from the old
        // page with the old total left jobs out of a list called complete, and two such days closed them. So a
        // resumed list reads page 0 again, for the total as it is now, then goes on one page before where it stopped.
        // If more than a page closed, jobs moved into pages it doesn't read again: then the list closes nothing today.
        int resumeAt = resumed == null ? 1 : Math.max(1, resumed.nextPage() - 1);
        boolean moved = false;
        for (int page = 0; page < maxPages; page = page == 0 ? resumeAt : page + 1) {
            JsonNode body;
            try {
                body = page(list, india, page * PAGE_SIZE);
            } catch (SourceException e) {
                // Issue #226: keep what was read. The full list stays due, and the next check reads on from here,
                // or from where the list it resumed had stopped, if this one stopped before getting that far.
                if (resumable && (pagesRead > 0 || resumed != null)) {
                    int next = resumed == null ? page : Math.max(page, resumed.nextPage());
                    unfinished.put(token, new Unfinished(day, india, next, List.copyOf(jobs)));
                }
                boolean slowDown = e.kind() == Kind.RATE_LIMITED || e.kind() == Kind.DEFERRED;
                if (!resumable || !slowDown || pagesRead == 0) {
                    throw e; // nothing new read: the board fails or waits, as any call would
                }
                return new FetchResult.Jobs(jobs, etag, false);
            }
            pagesRead++;
            if (page == 0) {
                total = body.path("total").asInt(0); // only the first page says it
                if (total > PAGE_SIZE) {
                    resumeAt = Math.min(resumeAt, (total - 1) / PAGE_SIZE); // a list that shrank: its last page
                }
            }
            // The pages between page 0 and this one were read before the cut. Jobs closed since moved them up by under
            // a page only if this page starts with a job read then.
            boolean afterTheGap = resumed != null && resumed.nextPage() >= 2 && page == resumeAt;
            int listed = 0;
            int oldest = 0;
            for (JsonNode posting : body.path("jobPostings")) {
                listed++;
                SourceJob job = job(posting, base, site, now);
                if (afterTheGap && listed == 1) {
                    moved = job == null || !ids.contains(job.externalId());
                }
                if (job != null && ids.add(job.externalId())) { // pages read again add only the jobs not yet listed
                    jobs.add(job);
                }
                oldest = Math.max(oldest, daysAgo(text(posting, "postedOn")));
            }
            if (afterTheGap && listed == 0) {
                moved = true;
            }
            // The end: a short page, or the total reached. Without a total, keep paging rather than call a cut list whole.
            if (listed < PAGE_SIZE || (total > 0 && (page + 1) * PAGE_SIZE >= total)) {
                complete = true;
                break;
            }
            if (!full && oldest >= RECENT_DAYS) {
                break;
            }
        }
        if (moved) {
            log.info("Workday board {}: the list moved more than a page while cut short; it closes no jobs today", token);
        }
        return new FetchResult.Jobs(jobs, nextEtag, complete && !moved);
    }

    /** A full list cut short on {@code day}: what it had read, and the page to go on from. */
    record Unfinished(LocalDate day, Map<String, List<String>> india, int nextPage, List<SourceJob> jobs) {}

    /**
     * The day a board's full list belongs to (issue #155). A board's day starts at its own minute of the IST day,
     * taken from its token, so it turns once every 24 hours, and the boards' days turn evenly across all 24 hours.
     * With one shared midnight, every Workday board's full list came due in the same ~45 minutes, a burst of hundreds
     * of calls that Workday answered with 429s.
     */
    static LocalDate fullListDay(String token, Instant now) {
        CRC32 crc = new CRC32(); // spreads look-alike tokens (acme.wd1.Careers, acme2.wd1.Careers) evenly
        crc.update(token.getBytes(StandardCharsets.UTF_8));
        long offset = crc.getValue() % MINUTES_PER_DAY;
        return LocalDate.ofInstant(now.minus(Duration.ofMinutes(offset)), IST);
    }

    /**
     * Whether a board is due a full list: never listed in full, or last listed on an earlier day than its current
     * one. A stored day later than the board's day was written under the old midnight rule, and the board waits for
     * its own day to pass it, so switching rules sends no burst of extra full lists.
     */
    static boolean fullListDue(String etag, LocalDate day) {
        if (etag == null || !etag.startsWith(FULL_LIST_MARK)) {
            return true;
        }
        try {
            return LocalDate.parse(etag.substring(FULL_LIST_MARK.length())).isBefore(day);
        } catch (DateTimeParseException unreadable) {
            return true;
        }
    }

    /** Detail calls need only each job's id and link (issue #241). */
    @Override
    public boolean describesFromLinks() {
        return true;
    }

    /**
     * One detail call per job without a description; a job that's gone by now is left out. Issue #226: a 429 or a
     * pause after some jobs were described stops the calls but keeps those; the rest are left out, stay new, and are
     * described at a later check. Only when none could be described does it fail.
     */
    @Override
    public List<SourceJob> describe(String token, List<SourceJob> jobs) {
        Site site = Site.of(token);
        String base = base(site);
        String sitePrefix = base + "/" + site.name();
        List<SourceJob> described = new ArrayList<>(jobs.size());
        int calls = 0;
        boolean stopped = false;
        for (SourceJob job : jobs) {
            if (job.description() != null || !job.url().startsWith(sitePrefix + "/")) {
                described.add(job);
                continue;
            }
            if (stopped) {
                continue;
            }
            URI detail;
            try {
                detail = URI.create(base + "/wday/cxs/" + site.tenant() + "/" + site.name()
                        + job.url().substring(sitePrefix.length()));
            } catch (IllegalArgumentException notAUri) {
                continue; // a path we can't call; the job stays undescribed rather than failing the board
            }
            JsonNode info;
            try {
                URI uri = detail;
                SourceHttp.Result<JsonNode> answer = call(() -> http.get(uri, null, in -> mapper.readTree(in)));
                calls++;
                info = answer instanceof SourceHttp.Result.Ok<JsonNode>(JsonNode body, String ignored)
                        ? body.path("jobPostingInfo") : null;
            } catch (SourceException e) {
                if (e.kind() == Kind.NOT_FOUND) {
                    calls++;
                    continue; // closed between the list and now
                }
                if ((e.kind() == Kind.RATE_LIMITED || e.kind() == Kind.DEFERRED) && calls > 0) {
                    stopped = true; // keep the ones described; the rest wait for a later check
                    continue;
                }
                throw e;
            }
            if (info == null || info.isMissingNode() || text(info, "title") == null) {
                continue;
            }
            described.add(new SourceJob(job.externalId(), job.title(), job.url(), places(info, job.locationRaw()),
                    job.departments(), job.publishedAt(), description(info)));
        }
        return described;
    }

    private String base(Site site) {
        return baseUrlTemplate.replace("{host}", site.host());
    }

    private JsonNode page(URI list, Map<String, List<String>> facets, int offset) {
        Map<String, Object> request = new LinkedHashMap<>();
        request.put("appliedFacets", facets);
        request.put("limit", PAGE_SIZE);
        request.put("offset", offset);
        request.put("searchText", "");
        String json = mapper.writeValueAsString(request);
        return call(() -> http.post(list, json, in -> mapper.readTree(in)));
    }

    /**
     * Waits for Workday's next free slot and makes the call. During a pause after a 429 the call isn't sent, even if
     * the 429 came while it waited its turn; a 429 starts or lengthens the pause, and an answered call resets it.
     */
    private <T> T call(Supplier<T> request) {
        long wait;
        synchronized (gate) {
            refuseWhilePaused();
            long t = System.nanoTime();
            long slot = nextSlot == Long.MIN_VALUE || nextSlot - t < 0 ? t : nextSlot;
            nextSlot = slot + pace;
            wait = slot - t;
        }
        if (wait > 0) {
            try {
                Thread.sleep(Duration.ofNanos(wait));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new SourceException(Kind.NETWORK, 0, null, "interrupted", e);
            }
            synchronized (gate) {
                refuseWhilePaused();
            }
        }
        try {
            T answer = request.get();
            synchronized (gate) {
                strikes = 0;
                if (++answeredInRow >= EASE_AFTER) { // Workday has kept up: a little quicker again
                    answeredInRow = 0;
                    pace = Math.max(gap.toNanos(), pace * 3 / 4);
                }
            }
            return answer;
        } catch (SourceException e) {
            if (e.kind() == Kind.RATE_LIMITED) {
                pause(e.retryAfter());
            }
            throw e;
        }
    }

    private void refuseWhilePaused() {
        Instant now = clock.instant();
        if (now.isBefore(pausedUntil)) {
            throw new SourceException(Kind.DEFERRED, 0, Duration.between(now, pausedUntil),
                    "Workday is pausing after a 429; not sent", null);
        }
    }

    /**
     * Starts a pause: {@link #PAUSE}, doubled for each 429 in a row before this one, or the Retry-After if longer, at
     * most {@link #MAX_PAUSE}. Calls already on their way when the pause began may come back 429 too; they don't
     * double it again. Issue #226: it also doubles the time between calls, up to {@link #MAX_GAP}, so the calls after
     * the pause come slower instead of running into the limit again within the tick.
     */
    private void pause(Duration retryAfter) {
        synchronized (gate) {
            Instant now = clock.instant();
            if (now.isBefore(pausedUntil)) {
                return;
            }
            Duration pause = PAUSE.multipliedBy(1L << Math.min(strikes, 4));
            if (retryAfter != null && retryAfter.compareTo(pause) > 0) {
                pause = retryAfter;
            }
            if (pause.compareTo(MAX_PAUSE) > 0) {
                pause = MAX_PAUSE;
            }
            strikes++;
            pausedUntil = now.plus(pause);
            pace = Math.min(Math.max(pace, gap.toNanos()) * 2, Math.max(MAX_GAP.toNanos(), gap.toNanos()));
            answeredInRow = 0;
        }
    }

    private static SourceJob job(JsonNode posting, String base, Site site, Instant now) {
        String path = text(posting, "externalPath");
        String title = text(posting, "title");
        if (path == null || title == null || !path.startsWith("/")) {
            return null;
        }
        int days = daysAgo(text(posting, "postedOn"));
        return new SourceJob(id(path), title, base + "/" + site.name() + path, listedPlace(text(posting, "locationsText")),
                List.of(), days == Integer.MAX_VALUE ? null : now.minus(Duration.ofDays(days)), null);
    }

    /**
     * The requisition at the end of the path, e.g. {@code JR2030586} from {@code /job/India-Pune/Senior-Data-
     * Platform-Engineer_JR2030586}, so a retitled or moved job keeps its id. A second posting of one requisition
     * ends in {@code -1}, which stays. Without an underscore, the last segment is the id.
     */
    static String id(String externalPath) {
        String last = externalPath.substring(externalPath.lastIndexOf('/') + 1);
        int underscore = last.lastIndexOf('_');
        return underscore >= 0 && underscore < last.length() - 1 ? last.substring(underscore + 1) : last;
    }

    /**
     * "India, Pune" as listed; "3 Locations" becomes "India (3 locations)", since the list is filtered to India. A
     * site code such as "IND07" gets ", India", so the live feed's India filter and the catch-up still find it.
     */
    static String listedPlace(String locationsText) {
        if (locationsText == null || locationsText.isBlank()) {
            return "India";
        }
        String text = locationsText.strip();
        return SEVERAL_PLACES.matcher(text).matches() ? "India (" + text.toLowerCase(Locale.ROOT) + ")" : inIndia(text);
    }

    /** Every job on these lists is in India; says so when the site's own place names don't. */
    static String inIndia(String place) {
        return CatchUp.isIndian(place) ? place : place + ", India";
    }

    /** Every place a job's detail names, e.g. "India, Pune / India, Hyderabad". */
    static String places(JsonNode info, String fallback) {
        List<String> places = new ArrayList<>();
        String primary = text(info, "location");
        if (primary != null && !primary.isBlank()) {
            places.add(primary.strip());
        }
        for (JsonNode more : info.path("additionalLocations")) {
            String place = more.asString("").strip();
            if (!place.isEmpty() && !places.contains(place)) {
                places.add(place);
            }
        }
        return places.isEmpty() ? fallback : inIndia(String.join(" / ", places));
    }

    /**
     * Days since posting, from "Posted Today", "Posted Yesterday", "Posted 4 Days Ago" or "Posted 30+ Days Ago";
     * {@link Integer#MAX_VALUE} when unreadable, which also stops a regular check's paging.
     */
    static int daysAgo(String postedOn) {
        if (postedOn == null) {
            return Integer.MAX_VALUE;
        }
        String text = postedOn.toLowerCase(Locale.ROOT);
        if (text.contains("today")) {
            return 0;
        }
        if (text.contains("yesterday")) {
            return 1;
        }
        Matcher m = DAYS_AGO.matcher(text);
        return m.find() ? Integer.parseInt(m.group(1)) : Integer.MAX_VALUE;
    }

    /** The time type first, when given, then the description as plain text. */
    private static String description(JsonNode info) {
        String timeType = text(info, "timeType");
        String body = HtmlText.toPlainText(text(info, "jobDescription"));
        return HtmlText.normalize((timeType == null || timeType.isBlank() ? "" : "Time type: " + timeType.strip() + ".\n\n")
                + (body == null ? "" : body));
    }

    /**
     * Which facet values mean India: a country facet's "India" first, then any facet's "India" (some sites build
     * their own location tree), then every location value in India. Empty when the site has no jobs in India now.
     */
    static Map<String, List<String>> indiaFilter(JsonNode facets) {
        List<String[]> values = new ArrayList<>(); // {parameter, descriptor, id}
        collect(facets, values);
        for (boolean countryOnly : new boolean[] {true, false}) {
            for (String[] v : values) {
                if ("india".equalsIgnoreCase(v[1].strip())
                        && (!countryOnly || v[0].toLowerCase(Locale.ROOT).contains("country"))) {
                    return Map.of(v[0], List.of(v[2]));
                }
            }
        }
        Map<String, List<String>> places = new LinkedHashMap<>();
        for (String[] v : values) {
            if (v[0].toLowerCase(Locale.ROOT).contains("location") && CatchUp.isIndian(v[1])) {
                places.computeIfAbsent(v[0], k -> new ArrayList<>()).add(v[2]);
            }
        }
        return places.entrySet().stream().max(java.util.Comparator.comparingInt(e -> e.getValue().size()))
                .map(e -> Map.of(e.getKey(), List.copyOf(e.getValue()))).orElse(Map.of());
    }

    /** Leaf values of the facet tree, with the parameter they belong to; groups nest facets in their values. */
    private static void collect(Iterable<JsonNode> facets, List<String[]> into) {
        for (JsonNode facet : facets) {
            String parameter = text(facet, "facetParameter");
            for (JsonNode value : facet.path("values")) {
                if (value.has("values")) {
                    collect(List.of(value), into);
                } else if (parameter != null && text(value, "id") != null && text(value, "descriptor") != null) {
                    into.add(new String[] {parameter, text(value, "descriptor"), text(value, "id")});
                }
            }
        }
    }
}
