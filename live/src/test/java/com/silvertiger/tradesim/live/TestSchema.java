package com.silvertiger.tradesim.live;

import com.silvertiger.tradesim.persistence.Database;
import org.postgresql.ds.PGSimpleDataSource;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.UUID;

/** A private schema, dropped afterwards. Saved accounts are never touched. The connection can be "cut" to test failures. */
final class TestSchema implements AutoCloseable {

    static final class Cuttable extends PGSimpleDataSource {
        volatile boolean cut;

        @Override public Connection getConnection() throws SQLException {
            if (cut) throw new SQLException("connection cut by the test");
            return super.getConnection();
        }
    }

    final Cuttable dataSource = new Cuttable();
    private final String schema = "test_" + UUID.randomUUID().toString().replace("-", "");

    TestSchema() throws SQLException {
        PGSimpleDataSource real = (PGSimpleDataSource) Database.fromEnvironment();
        dataSource.setUrl(real.getUrl());
        dataSource.setUser(real.getUser());
        dataSource.setPassword(real.getPassword());
        dataSource.setReWriteBatchedInserts(true);
        try {
            sql("CREATE SCHEMA " + schema);
        } catch (SQLException e) {
            throw new SQLException("These tests need the database. Start it with: docker compose up -d --wait", e);
        }
        dataSource.setCurrentSchema(schema);
    }

    void sql(String statement) throws SQLException {
        try (Connection c = dataSource.getConnection(); Statement st = c.createStatement()) { st.execute(statement); }
    }

    @Override public void close() throws SQLException {
        dataSource.cut = false;
        dataSource.setCurrentSchema("public");
        sql("DROP SCHEMA " + schema + " CASCADE");
    }
}
