package ai.metermind.finance;

import jakarta.servlet.annotation.WebServlet;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;

/** Answers 200 only when the ledger can be read. */
@WebServlet("/health")
public class HealthServlet extends HttpServlet {
    @Override
    protected void doGet(HttpServletRequest request, HttpServletResponse response) throws IOException {
        ((Ledger) getServletContext().getAttribute(Startup.LEDGER)).entries(1);
        response.setContentType("text/plain");
        response.getWriter().print("UP");
    }
}
