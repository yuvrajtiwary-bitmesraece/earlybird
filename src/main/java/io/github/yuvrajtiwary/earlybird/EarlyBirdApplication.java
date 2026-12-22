package io.github.yuvrajtiwary.earlybird;

import io.github.yuvrajtiwary.earlybird.sources.ValidateBoardsCommand;
import io.github.yuvrajtiwary.earlybird.sources.discovery.DiscoverBoardsCommand;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

@SpringBootApplication
public class EarlyBirdApplication {

    public static void main(String[] args) {
        if (DiscoverBoardsCommand.requested(args)) {
            // Monthly board discovery (issue #28), run by GitHub Actions: no Spring context or database either.
            System.exit(DiscoverBoardsCommand.run(args));
        }
        if (ValidateBoardsCommand.requested(args)) {
            // A one-off check of the seed list: no Spring context, web server or database needed.
            System.exit(ValidateBoardsCommand.run(args));
        }
        quietConnectionChecks();
        SpringApplication.run(EarlyBirdApplication.class, args);
    }

    /** Re-check a pooled connection before use only when it sat idle longer than this (HikariCP's default: 0.5 s). */
    static final String CONNECTION_CHECK_AFTER_IDLE_MS = "30000";

    /**
     * Issue #222: every connection the pool hands out after half a second idle is checked first with a round trip to
     * the database, about 5,000 an hour, and Render's free plan counts every byte the app sends. A connection used in
     * the last 30 s is very likely still open; if it isn't, that one statement fails and is retried by its caller.
     * HikariCP reads the property when the pool starts, so it's set before Spring does. An explicit setting wins.
     */
    static void quietConnectionChecks() {
        if (System.getProperty("com.zaxxer.hikari.aliveBypassWindowMs") == null) {
            System.setProperty("com.zaxxer.hikari.aliveBypassWindowMs", CONNECTION_CHECK_AFTER_IDLE_MS);
        }
    }
}
