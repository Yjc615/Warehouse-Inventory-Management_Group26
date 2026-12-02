package wms;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.ArrayList;

public final class Database implements AutoCloseable {
    private final Connection connection;

    public Database(String url) throws Exception {
        connection = DriverManager.getConnection(url, "sa", "");
        for (String sql : Files.readString(Path.of("db/schema.sql")).split(";")) {
            if (!sql.isBlank()) {
                try (var statement = connection.createStatement()) {
                    statement.execute(sql);
                }
            }
        }
        updateMovementTypes();
    }

    private void updateMovementTypes() throws SQLException {
        var oldConstraints = new ArrayList<String>();
        String sql = """
                SELECT c.CONSTRAINT_NAME
                FROM INFORMATION_SCHEMA.CHECK_CONSTRAINTS c
                JOIN INFORMATION_SCHEMA.TABLE_CONSTRAINTS t
                  ON c.CONSTRAINT_SCHEMA=t.CONSTRAINT_SCHEMA AND c.CONSTRAINT_NAME=t.CONSTRAINT_NAME
                WHERE t.TABLE_SCHEMA='PUBLIC' AND t.TABLE_NAME='MOVEMENTS'
                  AND c.CHECK_CLAUSE LIKE '%''RECEIPT''%'
                  AND c.CHECK_CLAUSE NOT LIKE '%''DELETE''%'
                """;
        try (var s = connection.createStatement(); var rows = s.executeQuery(sql)) {
            while (rows.next()) oldConstraints.add(rows.getString(1));
        }
        for (String name : oldConstraints) {
            try (var s = connection.createStatement()) {
                s.execute("ALTER TABLE movements DROP CONSTRAINT \"" + name.replace("\"", "\"\"") + "\"");
                s.execute("ALTER TABLE movements ADD CONSTRAINT movement_type CHECK (type IN ('RECEIPT', 'RESERVE', 'DISPATCH', 'CANCEL', 'DELETE'))");
            }
        }
    }

    public interface Work<T> { T run(Connection c) throws Exception; }

    public synchronized <T> T inTransaction(Work<T> work) throws Exception {
        connection.setAutoCommit(false);
        try {
            T result = work.run(connection);
            connection.commit();
            return result;
        } catch (Exception e) {
            connection.rollback();
            throw e;
        } finally {
            connection.setAutoCommit(true);
        }
    }

    @Override
    public synchronized void close() throws SQLException {
        connection.close();
    }
}
