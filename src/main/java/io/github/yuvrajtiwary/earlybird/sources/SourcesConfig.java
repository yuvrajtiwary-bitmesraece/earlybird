package io.github.yuvrajtiwary.earlybird.sources;

import io.github.yuvrajtiwary.earlybird.config.ConditionalOnRole;
import io.github.yuvrajtiwary.earlybird.config.EarlyBirdProperties;
import io.github.yuvrajtiwary.earlybird.config.Role;
import io.github.yuvrajtiwary.earlybird.persistence.BoardRepository;
import io.github.yuvrajtiwary.earlybird.persistence.Source;
import io.github.yuvrajtiwary.earlybird.sources.SeedBoards.SeedBoard;
import io.micrometer.core.instrument.MeterRegistry;
import java.io.InputStreamReader;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.io.Resource;
import org.springframework.core.io.ResourceLoader;
import tools.jackson.databind.ObjectMapper;

/** Job-source beans for the poller role, and loading the seed boards at startup. */
@Configuration(proxyBeanMethods = false)
@ConditionalOnRole(Role.POLLER)
class SourcesConfig {

    private static final Logger log = LoggerFactory.getLogger(SourcesConfig.class);

    @Bean
    SourceHttp sourceHttp(EarlyBirdProperties properties, MeterRegistry meters) {
        return new SourceHttp(SourceHttp.userAgent(properties.publicBaseUrl().toString()), meters);
    }

    @Bean
    JobSources jobSources(SourceHttp http, ObjectMapper mapper, EarlyBirdProperties properties, java.time.Clock clock) {
        var urls = properties.sources();
        return JobSources.create(http, mapper, urls.greenhouseBaseUrl(), urls.leverBaseUrl(), urls.ashbyBaseUrl(),
                urls.kekaBaseUrl(), urls.workdayBaseUrl(), urls.eightfoldBaseUrl(), urls.oracleBaseUrl(),
                urls.zohoBaseUrl(), clock);
    }

    /**
     * Nightly catch-up of older open India jobs (issue #14), run by maintenance; smaller while the month's bandwidth is
     * short (issue #243).
     */
    @Bean
    io.github.yuvrajtiwary.earlybird.poller.CatchUp catchUp(
            io.github.yuvrajtiwary.earlybird.persistence.PostingRepository postings, BoardRepository boards,
            JobSources sources, java.time.Clock clock,
            org.springframework.beans.factory.ObjectProvider<io.github.yuvrajtiwary.earlybird.poller.EgressGovernor> governor) {
        return new io.github.yuvrajtiwary.earlybird.poller.CatchUp(postings, boards, sources, clock, () -> {
            var bytes = governor.getIfAvailable();
            return bytes == null ? 1 : bytes.share();
        });
    }

    /**
     * Adds any seed or discovered board (issue #28) not yet in the database. Existing boards are left alone
     * (insert-if-absent), apart from their website domain, which follows the file. Issue #247: the stored boards are
     * read first and only the differences written; writing every board on every start was ~0.35 MB going out.
     */
    @Bean
    ApplicationRunner seedBoardLoader(EarlyBirdProperties properties, ResourceLoader resources,
            BoardRepository boards) {
        return args -> {
            Map<BoardKey, String> stored = stored(boards);
            load("Seed boards", properties.sources().seedFile(), resources, boards, stored);
            load("Discovered boards", properties.sources().discoveredFile(), resources, boards, stored);
        };
    }

    /** A board's identity: its platform and token. */
    record BoardKey(Source source, String token) {}

    /** What seed loading wrote: boards added, domains set. */
    record Applied(int added, int domains) {}

    /** The stored boards with their domains; a board without a domain maps to null. */
    static Map<BoardKey, String> stored(BoardRepository boards) {
        Map<BoardKey, String> stored = new HashMap<>();
        for (BoardRepository.Stored board : boards.findAllStored()) {
            stored.put(new BoardKey(board.source(), board.token()), board.domain());
        }
        return stored;
    }

    /**
     * Writes the seeds that aren't stored yet and the domains that differ from the stored ones, and records what it
     * wrote in {@code stored}, so a board listed twice (in both files) is written at most once.
     */
    static Applied apply(List<SeedBoard> seeds, Map<BoardKey, String> stored, BoardRepository boards) {
        int added = 0;
        int domains = 0;
        for (SeedBoard seed : seeds) {
            BoardKey key = new BoardKey(seed.source(), seed.token());
            if (!stored.containsKey(key)) {
                if (boards.insertIfAbsent(seed.source(), seed.token(), seed.company())) {
                    added++;
                }
                stored.put(key, null);
            }
            if (seed.domain() != null && !seed.domain().equals(stored.get(key))) {
                if (boards.updateDomain(seed.source(), seed.token(), seed.domain())) {
                    domains++;
                }
                stored.put(key, seed.domain());
            }
        }
        return new Applied(added, domains);
    }

    private static void load(String what, String location, ResourceLoader resources, BoardRepository boards,
            Map<BoardKey, String> stored) throws java.io.IOException {
        if (location == null || location.isBlank()) {
            log.info("{}: skipped (no file configured)", what);
            return;
        }
        Resource resource = resources.getResource(location);
        List<SeedBoard> seeds;
        try (Reader reader = new InputStreamReader(resource.getInputStream(), StandardCharsets.UTF_8)) {
            seeds = SeedBoards.parse(reader);
        }
        Applied applied = apply(seeds, stored, boards);
        log.info("{}: {} in {}, {} newly added, {} domains set", what, seeds.size(), location, applied.added(),
                applied.domains());
    }
}
