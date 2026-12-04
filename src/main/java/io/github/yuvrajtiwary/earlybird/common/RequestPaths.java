package io.github.yuvrajtiwary.earlybird.common;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.util.StringUtils;
import org.springframework.web.util.UrlPathHelper;

/**
 * The path a filter should judge a request by (issue #184). The raw request URI is what the client typed, and Spring
 * routes on something else: the percent-decoded path without {@code ;} parameters. {@code /actuator/%70rometheus} and
 * {@code /actuator;x/prometheus} both reach the Prometheus endpoint while their raw URI doesn't start with its path.
 * So filters decode, drop the parameters, merge {@code //} and resolve {@code .} and {@code ..} segments first.
 */
public final class RequestPaths {

    private RequestPaths() {}

    /** The request's path within the application, decoded and normalised; never null. */
    public static String of(HttpServletRequest request) {
        String path = UrlPathHelper.defaultInstance.getPathWithinApplication(request);
        String clean = StringUtils.cleanPath(path);
        return clean.startsWith("/") ? clean : "/" + clean;
    }
}
