package io.github.yuvrajtiwary.earlybird.telegram;

import io.github.yuvrajtiwary.earlybird.common.PrepLink;
import io.github.yuvrajtiwary.earlybird.common.RateLimiter;
import io.github.yuvrajtiwary.earlybird.common.redis.RedisConfig;
import io.github.yuvrajtiwary.earlybird.common.redis.RedisGuard;
import org.springframework.beans.factory.annotation.Qualifier;
import io.github.yuvrajtiwary.earlybird.config.ConditionalOnRole;
import io.github.yuvrajtiwary.earlybird.config.EarlyBirdProperties;
import io.github.yuvrajtiwary.earlybird.config.Role;
import io.github.yuvrajtiwary.earlybird.enrich.GeminiBudget;
import io.github.yuvrajtiwary.earlybird.events.KafkaMonitor;
import io.github.yuvrajtiwary.earlybird.ops.InternalJobs;
import io.github.yuvrajtiwary.earlybird.persistence.AlertRepository;
import io.github.yuvrajtiwary.earlybird.persistence.BotSessionRepository;
import io.github.yuvrajtiwary.earlybird.persistence.OpsStatsRepository;
import io.github.yuvrajtiwary.earlybird.persistence.TelegramUpdateRepository;
import io.github.yuvrajtiwary.earlybird.persistence.UserRepository;
import io.github.yuvrajtiwary.earlybird.matching.RecentMatches;
import io.github.yuvrajtiwary.earlybird.poller.TickService;
import io.github.yuvrajtiwary.earlybird.profiles.ProfileService;
import io.github.yuvrajtiwary.earlybird.profiles.ResumeAnalyzer;
import io.github.yuvrajtiwary.earlybird.telegram.api.TelegramApi;
import io.github.yuvrajtiwary.earlybird.telegram.api.TelegramException;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Clock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.ApplicationListener;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import tools.jackson.databind.ObjectMapper;

@Configuration(proxyBeanMethods = false)
class TelegramConfig {

    private static final Logger log = LoggerFactory.getLogger(TelegramConfig.class);

    /** The client is shared by the bot and (Block 4) the notifier. */
    @Bean
    @ConditionalOnRole({Role.BOT, Role.NOTIFIER})
    TelegramApi telegramApi(EarlyBirdProperties properties,
            @Qualifier(RedisConfig.SHARED_RATE_LIMITER) RateLimiter sharedRateLimiter) {
        var telegram = properties.telegram();
        return new TelegramApi(telegram.apiBaseUrl(), telegram.botToken(), sharedRateLimiter,
                telegram.globalRatePerSec());
    }

    /** Header cards above the bot's own messages and the digest (issue #20). */
    @Bean
    @ConditionalOnRole({Role.BOT, Role.NOTIFIER})
    Cards cards(EarlyBirdProperties properties) {
        return new Cards(properties.publicBaseUrl().toString());
    }

    @Configuration(proxyBeanMethods = false)
    @ConditionalOnRole(Role.BOT)
    static class BotBeans {

        @Bean
        SessionStore sessionStore(BotSessionRepository sessions, ObjectMapper mapper, Clock clock) {
            return new SessionStore(sessions, mapper, clock);
        }

        @Bean
        ProfileFlows profileFlows(TelegramApi api, UserRepository users, SessionStore sessions,
                ProfileService profiles, Clock clock, ObjectProvider<RecentMatches> recentMatches, Cards cards,
                RateLimiter rateLimiter, EarlyBirdProperties properties) {
            return new ProfileFlows(api, users, sessions, profiles, clock, recentMatches, cards,
                    new NewUserGate(rateLimiter, properties.telegram().newUsersPerHour()));
        }

        @Bean
        ResumeUpload resumeUpload(TelegramApi api, SessionStore sessions, ProfileService profiles,
                ResumeAnalyzer analyzer, ProfileFlows flows, Cards cards, RateLimiter rateLimiter) {
            return new ResumeUpload(api, sessions, profiles, analyzer, flows, cards, rateLimiter);
        }

        @Bean
        AdminCommands adminCommands(TelegramApi api, OpsStatsRepository stats, ObjectProvider<GeminiBudget> budget,
                ObjectProvider<TickService> ticks, ObjectProvider<KafkaMonitor> kafka, ObjectProvider<RedisGuard> redis,
                ObjectProvider<MeterRegistry> metrics, InternalJobs jobs, RateLimiter rateLimiter, Clock clock) {
            return new AdminCommands(api, stats, budget, ticks, kafka, redis, metrics, jobs, rateLimiter, clock);
        }

        @Bean
        Bot bot(TelegramApi api, UserRepository users, AlertRepository alerts, SessionStore sessions,
                ProfileService profiles, ProfileFlows flows, ResumeUpload resume, AdminCommands admin,
                RateLimiter rateLimiter, Clock clock, EarlyBirdProperties properties, Cards cards) {
            return new Bot(api, users, alerts, sessions, profiles, flows, resume, admin, rateLimiter, clock,
                    properties.telegram().adminChatId(), cards, new PrepLink(properties.alerts().prepLinkTemplate()));
        }

        @Bean(destroyMethod = "close")
        UpdateDispatcher updateDispatcher(TelegramUpdateRepository seenUpdates, Bot bot) {
            return new UpdateDispatcher(seenUpdates, bot);
        }

        @Bean
        @ConditionalOnProperty(name = "earlybird.telegram.mode", havingValue = "polling", matchIfMissing = true)
        PollingReceiver pollingReceiver(TelegramApi api, UpdateDispatcher dispatcher) {
            return new PollingReceiver(api, dispatcher);
        }

        /** Webhook mode: point Telegram at us, then publish the menu and descriptions once the app is up. */
        @Bean
        @ConditionalOnProperty(name = "earlybird.telegram.mode", havingValue = "webhook")
        ApplicationListener<ApplicationReadyEvent> webhookRegistrar(TelegramApi api, EarlyBirdProperties properties) {
            return event -> {
                String url = properties.publicBaseUrl().toString().replaceAll("/+$", "") + WebhookController.PATH;
                try {
                    api.setWebhook(url, properties.telegram().webhookSecret());
                    log.info("Telegram: webhook set to {}", url);
                } catch (TelegramException e) {
                    // Not fatal: the app still serves pages, and a redeploy or restart tries again.
                    log.error("Telegram: could not set webhook: {}", e.getMessage());
                }
                BotProfile.publish(api);
            };
        }
    }
}
