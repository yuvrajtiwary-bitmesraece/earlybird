package io.github.yuvrajtiwary.earlybird.web;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpServletResponseWrapper;
import java.io.IOException;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Issue #184: the Netlify proxy in front of the site (deploy/netlify) doesn't keep proxied files on its edge for
 * plain {@code Cache-Control}: two fetches of one logo tile both went through to Render. Netlify caches what carries
 * {@code Netlify-CDN-Cache-Control}, so a year-long, immutable {@code Cache-Control} (versioned cards, logos, tiles
 * and pictures; see {@code WebConfig.staticCaching}) is repeated in that header. It is copied only when the resource
 * handler sets it, which it does only for a file it found: a 404 is never kept on the edge.
 */
class EdgeCaching extends OncePerRequestFilter {

    static final String NETLIFY = "Netlify-CDN-Cache-Control";

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        chain.doFilter(request, new HttpServletResponseWrapper(response) {
            @Override
            public void setHeader(String name, String value) {
                super.setHeader(name, value);
                mirror(name, value);
            }

            @Override
            public void addHeader(String name, String value) {
                super.addHeader(name, value);
                mirror(name, value);
            }

            private void mirror(String name, String value) {
                if ("Cache-Control".equalsIgnoreCase(name) && value != null && value.contains("immutable")) {
                    super.setHeader(NETLIFY, value);
                }
            }
        });
    }
}
