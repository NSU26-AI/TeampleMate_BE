package com.teamplemate.shared.security;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
public class InviteTokenMaskingFilter extends OncePerRequestFilter {
    private static final String PREFIX = "/api/v1/invites/";
    private static final String ATTRIBUTE = InviteTokenMaskingFilter.class.getName() + ".token";

    public static boolean isPreview(HttpServletRequest request) {
        String path = request.getRequestURI().substring(request.getContextPath().length());
        return "GET".equals(request.getMethod()) && path.startsWith(PREFIX)
                && !path.substring(PREFIX.length()).isEmpty() && !path.substring(PREFIX.length()).contains("/");
    }

    public static String token(HttpServletRequest request) {
        Object token = request.getAttribute(ATTRIBUTE);
        return token instanceof MaskedToken masked ? masked.value : null;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String path = request.getRequestURI().substring(request.getContextPath().length());
        if (!path.startsWith(PREFIX) || path.length() == PREFIX.length()) {
            chain.doFilter(request, response);
            return;
        }
        String uri = request.getRequestURI();
        String tail = path.substring(PREFIX.length());
        request.setAttribute(ATTRIBUTE, new MaskedToken(tail.split("/", -1)[0]));
        String maskedPath = PREFIX + tail.replaceAll("[^/]+", "redacted");
        String maskedUri = request.getContextPath() + maskedPath;
        String maskedUrl = request.getRequestURL().substring(0, request.getRequestURL().length() - uri.length()) + maskedUri;
        chain.doFilter(new HttpServletRequestWrapper(request) {
            @Override public String getRequestURI() { return maskedUri; }
            @Override public String getServletPath() { return maskedPath; }
            @Override public String getPathInfo() { return null; }
            @Override public StringBuffer getRequestURL() { return new StringBuffer(maskedUrl); }
            @Override public String getQueryString() { return null; }
        }, response);
    }

    private static final class MaskedToken {
        private final String value;
        private MaskedToken(String value) { this.value = value; }
        @Override public String toString() { return "redacted"; }
    }
}
