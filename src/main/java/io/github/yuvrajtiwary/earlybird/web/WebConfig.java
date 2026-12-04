package io.github.yuvrajtiwary.earlybird.web;

import io.github.yuvrajtiwary.earlybird.common.AdminAlerts;
import io.github.yuvrajtiwary.earlybird.common.PrepLink;
import io.github.yuvrajtiwary.earlybird.common.redis.RedisGuard;
import io.github.yuvrajtiwary.earlybird.config.ConditionalOnRole;
import io.github.yuvrajtiwary.earlybird.config.EarlyBirdProperties;
import io.github.yuvrajtiwary.earlybird.config.Role;
import io.github.yuvrajtiwary.earlybird.enrich.GeminiBudget;
import io.github.yuvrajtiwary.earlybird.events.KafkaMonitor;
import io.github.yuvrajtiwary.earlybird.persistence.PublicStatsRepository;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.time.Clock;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.filter.OncePerRequestFilter;

/** The public website (spec 3.12), only in processes with the web role. */
@Configuration(proxyBeanMethods = false)
@ConditionalOnRole(Role.WEB)
class WebConfig {

    /** The company domains with a small logo tile in {@code static/logos/mini/} (issue #94), read once from the jar. */
    @Bean
    PublicData publicData(PublicStatsRepository stats, ObjectProvider<KafkaMonitor> kafka,
            ObjectProvider<RedisGuard> redis, ObjectProvider<GeminiBudget> gemini, Clock clock,
            EarlyBirdProperties properties) throws IOException {
        java.util.Set<String> domains = new java.util.HashSet<>();
        for (var tile : new org.springframework.core.io.support.PathMatchingResourcePatternResolver()
                .getResources("classpath:static/logos/mini/*.png")) {
            String name = tile.getFilename();
            if (name != null) {
                domains.add(name.substring(0, name.length() - ".png".length()));
            }
        }
        return new PublicData(stats, kafka, redis, gemini, clock, domains,
                new PrepLink(properties.alerts().prepLinkTemplate()));
    }

    /**
     * Per-address limits and daily budgets for pages, API and images (issue #56). Providers, not the beans
     * themselves: this filter is created while the web server starts, before the settings may be bound.
     */
    @Bean
    TrafficLimits trafficLimits(ObjectProvider<AdminAlerts> admin, ObjectProvider<MeterRegistry> meters,
            ObjectProvider<OutboundBudget> outbound) {
        return new TrafficLimits(admin::getObject, meters::getObject, outbound::getObject, System::nanoTime);
    }

    /** Issue #143: the web layer's bytes today, against a daily budget. */
    @Bean
    OutboundBudget outboundBudget() {
        return new OutboundBudget(Clock.systemUTC());
    }

    /** Counts every response's bytes, after compression, into the budget. */
    @Bean
    org.springframework.boot.web.server.WebServerFactoryCustomizer<
            org.springframework.boot.tomcat.servlet.TomcatServletWebServerFactory> outboundBytes(
            ObjectProvider<OutboundBudget> budget) {
        return factory -> factory.addContextValves(new OutboundBytesValve(budget.getObject()));
    }

    /**
     * Card, logo and website picture ({@code /img/}, issue #98) URLs carry {@code ?v=}, and a changed picture gets a
     * new version, so browsers and edges may keep them for a year; the stylesheet for a day (issue #56). The site's
     * icons (issue #60) sit at the fixed addresses browsers and phones ask for, so they can't be versioned: a week.
     */
    @Bean
    org.springframework.web.servlet.config.annotation.WebMvcConfigurer staticCaching() {
        return new org.springframework.web.servlet.config.annotation.WebMvcConfigurer() {
            @Override
            public void addResourceHandlers(
                    org.springframework.web.servlet.config.annotation.ResourceHandlerRegistry registry) {
                var year = org.springframework.http.CacheControl.maxAge(java.time.Duration.ofDays(365))
                        .cachePublic().immutable();
                registry.addResourceHandler("/cards/**").addResourceLocations("classpath:/static/cards/")
                        .setCacheControl(year);
                registry.addResourceHandler("/logos/**").addResourceLocations("classpath:/static/logos/")
                        .setCacheControl(year);
                registry.addResourceHandler("/img/**").addResourceLocations("classpath:/static/img/")
                        .setCacheControl(year);
                registry.addResourceHandler("/style.css").addResourceLocations("classpath:/static/")
                        .setCacheControl(org.springframework.http.CacheControl.maxAge(java.time.Duration.ofDays(1))
                                .cachePublic());
                registry.addResourceHandler("/favicon.ico", "/apple-touch-icon.png")
                        .addResourceLocations("classpath:/static/")
                        .setCacheControl(org.springframework.http.CacheControl.maxAge(java.time.Duration.ofDays(7))
                                .cachePublic());
            }
        };
    }

    /** Issue #184: repeats a year-long Cache-Control for Netlify's edge, which ignores the plain header on proxies. */
    @Bean
    EdgeCaching edgeCaching() {
        return new EdgeCaching();
    }

    /**
     * Spec 3.12's headers on every response. The CSP allows only this site's own files: no inline scripts or
     * styles, no external fonts or trackers, and no framing (clickjacking).
     */
    @Bean
    OncePerRequestFilter securityHeaders() {
        return new OncePerRequestFilter() {
            @Override
            protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
                    FilterChain chain) throws ServletException, IOException {
                response.setHeader("Content-Security-Policy",
                        "default-src 'self'; frame-ancestors 'none'; base-uri 'none'; form-action 'self'");
                response.setHeader("X-Content-Type-Options", "nosniff");
                response.setHeader("Referrer-Policy", "strict-origin-when-cross-origin");
                chain.doFilter(request, response);
            }
        };
    }
}
