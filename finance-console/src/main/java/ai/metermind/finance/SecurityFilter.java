package ai.metermind.finance;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.annotation.WebFilter;
import jakarta.servlet.http.HttpFilter;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.UUID;

/** Runs before every page: checks the CSRF token on each POST, then the login. */
@WebFilter("/*")
public class SecurityFilter extends HttpFilter {
    static final String USER = "user";
    static final String CSRF = "csrf";

    @Override
    protected void doFilter(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws IOException, ServletException {
        request.setCharacterEncoding("UTF-8");
        response.setHeader("X-Content-Type-Options", "nosniff");
        response.setHeader("Content-Security-Policy", "default-src 'none'; style-src 'self'; form-action 'self'; frame-ancestors 'none'");

        String path = request.getServletPath();
        // Webhooks prove who they are with a signature, not with a session.
        if (path.equals("/webhooks/metermind") || path.equals("/style.css") || path.equals("/health")) {
            chain.doFilter(request, response);
            return;
        }
        response.setHeader("Cache-Control", "no-store");

        var session = request.getSession();
        if (session.getAttribute(CSRF) == null) session.setAttribute(CSRF, UUID.randomUUID().toString());
        if (request.getMethod().equals("POST") && !session.getAttribute(CSRF).equals(request.getParameter(CSRF))) {
            response.sendError(HttpServletResponse.SC_FORBIDDEN);
            return;
        }
        if (session.getAttribute(USER) == null && !path.equals("/login")) {
            response.sendRedirect(request.getContextPath() + "/login");
            return;
        }
        chain.doFilter(request, response);
    }
}
