package com.silvertiger.tradesim.live;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.Set;

/**
 * There is no login, because only this computer can connect. But any web page open in the browser can also send requests
 * to this computer, so requests that another site made, or that came through another name, are turned away.
 */
@Component
class LocalOnlyFilter extends OncePerRequestFilter {

    private static final Set<String> HERE = Set.of("localhost", "127.0.0.1");

    @Override protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String origin = request.getHeader("Origin");
        String self = "http://" + request.getHeader("Host");
        if (!HERE.contains(request.getServerName()) || (origin != null && !origin.equals(self))) {
            response.sendError(HttpServletResponse.SC_FORBIDDEN);
            return;
        }
        chain.doFilter(request, response);
    }
}
