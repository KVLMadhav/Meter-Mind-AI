package ai.metermind.finance;

import com.zaxxer.hikari.HikariDataSource;
import jakarta.servlet.ServletContextEvent;
import jakarta.servlet.ServletContextListener;
import jakarta.servlet.annotation.WebListener;
import java.util.Map;
import org.flywaydb.core.Flyway;

/** Runs once when Tomcat starts the application: updates the schema and shares one Ledger with all servlets. */
@WebListener
public class Startup implements ServletContextListener {
    static final String LEDGER = "ledger";
    static final String SETTINGS = "settings";

    private HikariDataSource db;

    @Override
    public void contextInitialized(ServletContextEvent event) {
        var context = event.getServletContext();
        if (context.getAttribute(LEDGER) != null) return; // a test supplied its own
        Map<String, String> env = System.getenv();
        context.setAttribute(SETTINGS, Settings.from(env));
        db = connect(env);
        context.setAttribute(LEDGER, new OracleLedger(db));
    }

    static HikariDataSource connect(Map<String, String> env) {
        var db = new HikariDataSource();
        db.setDriverClassName("oracle.jdbc.OracleDriver");
        db.setJdbcUrl(Settings.required(env, "LEDGER_DB_URL"));
        db.setUsername(Settings.required(env, "LEDGER_DB_USER"));
        db.setPassword(Settings.required(env, "LEDGER_DB_PASSWORD"));
        db.setMaximumPoolSize(5);
        Flyway.configure(Startup.class.getClassLoader()).dataSource(db).load().migrate();
        return db;
    }

    @Override
    public void contextDestroyed(ServletContextEvent event) {
        if (db != null) db.close();
    }
}
