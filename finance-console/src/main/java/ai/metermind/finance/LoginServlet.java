package ai.metermind.finance;

import jakarta.servlet.ServletException;
import jakarta.servlet.annotation.WebServlet;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

@WebServlet({"/login", "/logout"})
public class LoginServlet extends HttpServlet {
    @Override
    protected void doGet(HttpServletRequest request, HttpServletResponse response) throws ServletException, IOException {
        if (request.getServletPath().equals("/logout")) {
            response.sendError(HttpServletResponse.SC_METHOD_NOT_ALLOWED);
            return;
        }
        request.getRequestDispatcher("/WEB-INF/jsp/login.jsp").forward(request, response);
    }

    @Override
    protected void doPost(HttpServletRequest request, HttpServletResponse response) throws ServletException, IOException {
        if (request.getServletPath().equals("/logout")) {
            request.getSession().invalidate();
            response.sendRedirect(request.getContextPath() + "/login");
            return;
        }
        var settings = (Settings) getServletContext().getAttribute(Startup.SETTINGS);
        boolean userOk = same(settings.user(), request.getParameter("user"));
        boolean passwordOk = same(settings.password(), request.getParameter("password"));
        if (userOk && passwordOk) {
            request.changeSessionId(); // a session ID known before login is useless after it
            request.getSession().setAttribute(SecurityFilter.USER, settings.user());
            response.sendRedirect(request.getContextPath() + "/entries");
            return;
        }
        response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
        request.setAttribute("error", "Wrong user name or password");
        request.getRequestDispatcher("/WEB-INF/jsp/login.jsp").forward(request, response);
    }

    private static boolean same(String expected, String actual) {
        return actual != null && MessageDigest.isEqual(expected.getBytes(StandardCharsets.UTF_8),
                actual.getBytes(StandardCharsets.UTF_8));
    }
}
