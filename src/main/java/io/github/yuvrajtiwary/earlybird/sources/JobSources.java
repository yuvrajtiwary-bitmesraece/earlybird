package io.github.yuvrajtiwary.earlybird.sources;

import io.github.yuvrajtiwary.earlybird.persistence.Source;
import java.net.URI;
import java.time.Clock;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import tools.jackson.databind.ObjectMapper;

/** The {@link JobSource} for each platform. */
public final class JobSources {

    private final Map<Source, JobSource> bySource = new EnumMap<>(Source.class);

    public JobSources(List<JobSource> sources) {
        sources.forEach(s -> bySource.put(s.source(), s));
        for (Source s : Source.values()) {
            if (!bySource.containsKey(s)) {
                throw new IllegalArgumentException("no JobSource for " + s);
            }
        }
    }

    /**
     * @param keka    a URL template with a {@code {tenant}} placeholder, see {@link KekaSource#DEFAULT_BASE_URL}
     * @param workday a URL template with a {@code {host}} placeholder, see {@link WorkdaySource#DEFAULT_BASE_URL}
     * @param eightfold a URL template with a {@code {host}} placeholder, see {@link EightfoldSource#DEFAULT_BASE_URL}
     * @param oracle  a URL template with a {@code {host}} placeholder, see {@link OracleSource#DEFAULT_BASE_URL}
     * @param zoho    a URL template with a {@code {host}} placeholder, see {@link ZohoRecruitSource#DEFAULT_BASE_URL}
     */
    public static JobSources create(SourceHttp http, ObjectMapper mapper, URI greenhouse, URI lever, URI ashby,
            String keka, String workday, String eightfold, String oracle, String zoho, Clock clock) {
        return new JobSources(List.of(
                new GreenhouseSource(http, mapper, greenhouse),
                new LeverSource(http, mapper, lever),
                new AshbySource(http, mapper, ashby),
                new KekaSource(http, mapper, keka),
                new WorkdaySource(http, mapper, workday, clock),
                new EightfoldSource(http.withCookies(), mapper, eightfold, clock),
                new OracleSource(http, mapper, oracle, clock),
                new ZohoRecruitSource(http, mapper, zoho)));
    }

    /** Every platform at its real address, for the command-line tools. */
    public static JobSources live(SourceHttp http, ObjectMapper mapper) {
        return create(http, mapper, URI.create(GreenhouseSource.DEFAULT_BASE_URL), URI.create(LeverSource.DEFAULT_BASE_URL),
                URI.create(AshbySource.DEFAULT_BASE_URL), KekaSource.DEFAULT_BASE_URL, WorkdaySource.DEFAULT_BASE_URL,
                EightfoldSource.DEFAULT_BASE_URL, OracleSource.DEFAULT_BASE_URL, ZohoRecruitSource.DEFAULT_BASE_URL,
                Clock.systemUTC());
    }

    public JobSource get(Source source) {
        return bySource.get(source);
    }
}
