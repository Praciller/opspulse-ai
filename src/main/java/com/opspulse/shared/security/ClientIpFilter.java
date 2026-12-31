package com.opspulse.shared.security;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletRequest;
import jakarta.servlet.ServletRequestWrapper;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.Collections;
import java.util.regex.Pattern;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Makes {@code getRemoteAddr()} trustworthy for rate limits and audit rows.
 *
 * <p>Spring's ForwardedHeaderFilter, which runs just before this filter, takes the leftmost
 * X-Forwarded-For entry, and a client can choose that entry. This filter uses only the header that
 * the hosting proxy overwrites, or the address of the connection itself.
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 1)
public class ClientIpFilter extends OncePerRequestFilter {

    private static final Pattern IP_LITERAL = Pattern.compile("[0-9a-fA-F:.]{2,45}");

    private final String trustedHeader;

    public ClientIpFilter(@Value("${opspulse.security.client-ip-header:}") String trustedHeader) {
        this.trustedHeader = trustedHeader.trim();
    }

    @Override
    protected void doFilterInternal(
            HttpServletRequest request, HttpServletResponse response, FilterChain filterChain)
            throws ServletException, IOException {
        String clientIp = clientIp(request);
        filterChain.doFilter(
                new HttpServletRequestWrapper(request) {
                    @Override
                    public String getRemoteAddr() {
                        return clientIp;
                    }

                    @Override
                    public String getRemoteHost() {
                        return clientIp;
                    }
                },
                response);
    }

    private String clientIp(HttpServletRequest request) {
        if (!trustedHeader.isEmpty()) {
            var values = Collections.list(request.getHeaders(trustedHeader));
            if (values.size() == 1 && IP_LITERAL.matcher(values.getFirst().trim()).matches()) {
                return values.getFirst().trim();
            }
        }
        return connectionAddress(request);
    }

    private static String connectionAddress(ServletRequest request) {
        ServletRequest current = request;
        while (current instanceof ServletRequestWrapper wrapper) {
            current = wrapper.getRequest();
        }
        return current.getRemoteAddr();
    }
}
