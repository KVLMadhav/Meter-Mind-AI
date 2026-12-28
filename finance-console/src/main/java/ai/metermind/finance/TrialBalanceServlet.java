package ai.metermind.finance;

import jakarta.servlet.ServletException;
import jakarta.servlet.annotation.WebServlet;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.math.BigDecimal;
import java.util.TreeMap;

@WebServlet("/trial-balance")
public class TrialBalanceServlet extends HttpServlet {
    @Override
    protected void doGet(HttpServletRequest request, HttpServletResponse response) throws ServletException, IOException {
        var ledger = (Ledger) getServletContext().getAttribute(Startup.LEDGER);
        var rows = ledger.trialBalance();
        // Debits minus credits per currency. Zero means the books balance.
        var differences = new TreeMap<String, BigDecimal>();
        for (var row : rows) {
            differences.merge(row.getCurrency(), row.getDebit().subtract(row.getCredit()), BigDecimal::add);
        }
        request.setAttribute("rows", rows);
        request.setAttribute("differences", differences);
        request.getRequestDispatcher("/WEB-INF/jsp/trial-balance.jsp").forward(request, response);
    }
}
