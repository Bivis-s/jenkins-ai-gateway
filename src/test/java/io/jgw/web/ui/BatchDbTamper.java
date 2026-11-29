package io.jgw.web.ui;

import io.jgw.batch.BatchStore;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import org.springframework.test.util.ReflectionTestUtils;

/** Edits the running gateway's {@code batches.db} directly, as someone with write access to the data volume could. */
final class BatchDbTamper {

    private BatchDbTamper() {
    }

    static void exec(BatchStore store, String... statements) throws SQLException {
        try (Connection c = connect(store); Statement st = c.createStatement()) {
            st.execute("PRAGMA busy_timeout = 5000");
            for (String s : statements) {
                st.execute(s);
            }
        }
    }

    /** The first column of the first row of {@code query} as an SQL literal ({@code NULL} or {@code X'..'}). */
    static String literal(BatchStore store, String query) throws SQLException {
        try (Connection c = connect(store); Statement st = c.createStatement();
             java.sql.ResultSet rs = st.executeQuery("SELECT quote((" + query + "))")) {
            if (!rs.next()) {
                throw new SQLException("no row");
            }
            return rs.getString(1);
        }
    }

    private static Connection connect(BatchStore store) throws SQLException {
        Path db = (Path) ReflectionTestUtils.invokeMethod(ReflectionTestUtils.getField(store, "db"), "file");
        return DriverManager.getConnection("jdbc:sqlite:" + db.toAbsolutePath());
    }
}
