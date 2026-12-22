package io.github.yuvrajtiwary.earlybird.sources;

import io.github.yuvrajtiwary.earlybird.config.ConditionalOnRole;
import io.github.yuvrajtiwary.earlybird.config.EarlyBirdProperties;
import io.github.yuvrajtiwary.earlybird.config.Role;
import io.github.yuvrajtiwary.earlybird.persistence.BoardRepository;
import io.github.yuvrajtiwary.earlybird.sources.SeedBoards.SeedBoard;
import io.micrometer.core.instrument.MeterRegistry;
import java.io.InputStreamReader;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.util.List;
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
     * (insert-if-absent), apart from their website domain, which follows the file.
     */
    @Bean
    ApplicationRunner seedBoardLoader(EarlyBirdProperties properties, ResourceLoader resources,
            BoardRepository boards) {
        return args -> {
            load("Seed boards", properties.sources().seedFile(), resources, boards);
            load("Discovered boards", properties.sources().discoveredFile(), resources, boards);
        };
    }

    private static void load(String what, String location, ResourceLoader resources, BoardRepository boards)
            throws java.io.IOException {
        if (location == null || location.isBlank()) {
            log.info("{}: skipped (no file configured)", what);
            return;
        }
        Resource resource = resources.getResource(location);
        List<SeedBoard> seeds;
        try (Reader reader = new InputStreamReader(resource.getInputStream(), StandardCharsets.UTF_8)) {
            seeds = SeedBoards.parse(reader);
        }
        int added = 0;
        int domains = 0;
        for (SeedBoard seed : seeds) {
            if (boards.insertIfAbsent(seed.source(), seed.token(), seed.company())) {
                added++;
            }
            if (seed.domain() != null && boards.updateDomain(seed.source(), seed.token(), seed.domain())) {
                domains++;
            }
        }
        log.info("{}: {} in {}, {} newly added, {} domains set", what, seeds.size(), location, added, domains);
    }
}
