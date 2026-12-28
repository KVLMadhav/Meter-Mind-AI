package ai.metermind.finance;

import jakarta.servlet.ServletException;
import jakarta.servlet.annotation.WebServlet;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;

/** GET /entries lists entries, GET /entries?id=7 shows one, POST /entries reverses one. */
@WebServlet("/entries")
public class EntriesServlet extends HttpServlet {
    @Override
    protected void doGet(HttpServletRequest request, HttpServletResponse response) throws ServletException, IOException {
        if (request.getParameter("id") != null) {
            show(request, response, number(request.getParameter("id")));
            return;
        }
        int page = Math.clamp(number(request.getParameter("page")), 1, 10_000);
        request.setAttribute("page", page);
        request.setAttribute("pageSize", Ledger.PAGE_SIZE);
        request.setAttribute("entries", ledger().entries(page));
        request.getRequestDispatcher("/WEB-INF/jsp/entries.jsp").forward(request, response);
    }

    @Override
    protected void doPost(HttpServletRequest request, HttpServletResponse response) throws ServletException, IOException {
        long id = number(request.getParameter("id"));
        String reason = request.getParameter("reason");
        String user = (String) request.getSession().getAttribute(SecurityFilter.USER);
        try {
            if (reason != null && reason.length() > 200) throw new Ledger.Refused("The reason is too long");
            long reversal = ledger().reverse(id, reason, user);
            // Redirect after POST, so reloading the page cannot send the form again.
            response.sendRedirect(request.getContextPath() + "/entries?id=" + reversal);
        } catch (Ledger.Refused e) {
            response.setStatus(HttpServletResponse.SC_CONFLICT);
            request.setAttribute("error", e.getMessage());
            show(request, response, id);
        }
    }

    private void show(HttpServletRequest request, HttpServletResponse response, long id)
            throws ServletException, IOException {
        var entry = ledger().entry(id);
        if (entry.isEmpty()) {
            response.sendError(HttpServletResponse.SC_NOT_FOUND);
            return;
        }
        request.setAttribute("entry", entry.get());
        request.getRequestDispatcher("/WEB-INF/jsp/entry.jsp").forward(request, response);
    }

    private Ledger ledger() {
        return (Ledger) getServletContext().getAttribute(Startup.LEDGER);
    }

    /** Anything that is not a plain number becomes 0, which matches no entry. */
    private static long number(String text) {
        return text != null && text.matches("\\d{1,15}") ? Long.parseLong(text) : 0;
    }
}
