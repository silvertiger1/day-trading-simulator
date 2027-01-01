package com.silvertiger.tradesim.persistence;

import org.postgresql.ds.PGSimpleDataSource;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/** A private schema in the development database, dropped afterwards. Never touches saved accounts. */
final class TestDatabase implements AutoCloseable {
    final PGSimpleDataSource dataSource = (PGSimpleDataSource) Database.fromEnvironment();
    private final String schema = "test_" + UUID.randomUUID().toString().replace("-", "");

    TestDatabase() throws SQLException {
        try {
            sql("CREATE SCHEMA " + schema);
        } catch (SQLException e) {
            throw new SQLException("These tests need the database. Start it with: docker compose up -d --wait", e);
        }
        dataSource.setCurrentSchema(schema);
        Database.migrate(dataSource);
    }

    int sql(String statement) throws SQLException {
        try (Connection c = dataSource.getConnection(); Statement st = c.createStatement()) {
            return st.executeUpdate(statement);
        }
    }

    List<String> rows(String query) throws SQLException {
        try (Connection c = dataSource.getConnection(); Statement st = c.createStatement(); ResultSet rs = st.executeQuery(query)) {
            List<String> out = new ArrayList<>();
            int n = rs.getMetaData().getColumnCount();
            while (rs.next()) {
                StringBuilder row = new StringBuilder();
                for (int i = 1; i <= n; i++) row.append(rs.getString(i)).append('|');
                out.add(row.toString());
            }
            return out;
        }
    }

    long count(String query) throws SQLException {
        return Long.parseLong(rows(query).get(0).replace("|", ""));
    }

    /** Every saved row of an account except its own id and save bookkeeping, in a fixed order. */
    List<String> everythingSavedFor(long accountId) throws SQLException {
        List<String> all = new ArrayList<>(rows("SELECT event_cursor, command_count, finished, cash_cents, realized_pnl_cents,"
                + " fees_cents, unrealized_pnl_cents, margin_used_cents, margin_reserved_cents FROM account WHERE id = " + accountId));
        for (String table : List.of("simulated_order", "account_command", "simulated_fill", "position_lot",
                "fill_lot_consumption", "portfolio_position", "margin_call")) {
            for (String row : rows("SELECT to_jsonb(t) - 'account_id' FROM " + table + " t WHERE account_id = " + accountId
                    + " ORDER BY 1")) all.add(table + " " + row);
        }
        return all;
    }

    @Override public void close() throws SQLException {
        dataSource.setCurrentSchema("public");
        sql("DROP SCHEMA " + schema + " CASCADE");
    }
}
