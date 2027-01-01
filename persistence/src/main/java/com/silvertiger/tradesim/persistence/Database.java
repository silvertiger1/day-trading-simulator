package com.silvertiger.tradesim.persistence;

import org.postgresql.ds.PGSimpleDataSource;

import javax.sql.DataSource;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.HexFormat;
import java.util.List;

/**
 * Connects to PostgreSQL and brings its tables up to date.
 *
 * <p>Migration files follow Flyway's naming ({@code V1__name.sql}), so it could take over if this outgrows them. A migration that has been applied must never be edited; {@link #migrate} refuses to run if one was.
 */
public final class Database {

    /** In order. Add new migrations to the end. */
    private static final List<String> MIGRATIONS = List.of("V1__initial_schema.sql", "V2__fair_prices_and_partial_liquidation.sql");
    private static final long MIGRATION_LOCK = 7_241_990_331L;

    private Database() { }

    /**
     * Uses TRADESIM_DB_URL, TRADESIM_DB_USER and TRADESIM_DB_PASSWORD, falling back to the local Docker database in
     * docker-compose.yml.
     */
    public static DataSource fromEnvironment() {
        PGSimpleDataSource ds = new PGSimpleDataSource();
        ds.setUrl(env("TRADESIM_DB_URL", "jdbc:postgresql://localhost:5433/tradesim"));
        ds.setUser(env("TRADESIM_DB_USER", "tradesim"));
        ds.setPassword(env("TRADESIM_DB_PASSWORD", "tradesim"));
        ds.setReWriteBatchedInserts(true);
        return ds;
    }

    private static String env(String name, String fallback) {
        String v = System.getenv(name);
        return v == null || v.isBlank() ? fallback : v;
    }

    public static void migrate(DataSource dataSource) throws SQLException {
        try (Connection c = dataSource.getConnection(); Statement st = c.createStatement()) {
            c.setAutoCommit(false);
            st.execute("SELECT pg_advisory_xact_lock(" + MIGRATION_LOCK + ")"); // two programs starting at once
            st.execute("CREATE TABLE IF NOT EXISTS schema_migration ("
                    + "name text PRIMARY KEY, checksum text NOT NULL, applied_at timestamptz NOT NULL DEFAULT now())");
            for (String name : MIGRATIONS) {
                String sql = read(name);
                String checksum = sha256(sql);
                String applied = appliedChecksum(c, name);
                if (applied == null) {
                    st.execute(sql);
                    try (PreparedStatement ps = c.prepareStatement("INSERT INTO schema_migration (name, checksum) VALUES (?, ?)")) {
                        ps.setString(1, name);
                        ps.setString(2, checksum);
                        ps.executeUpdate();
                    }
                } else if (!applied.equals(checksum)) {
                    throw new IllegalStateException(name + " was changed after it was applied. Add a new migration instead.");
                }
            }
            c.commit();
        }
    }

    private static String appliedChecksum(Connection c, String name) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT checksum FROM schema_migration WHERE name = ?")) {
            ps.setString(1, name);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getString(1) : null;
            }
        }
    }

    private static String read(String name) {
        try (InputStream in = Database.class.getResourceAsStream("/db/migration/" + name)) {
            if (in == null) throw new IllegalStateException("missing migration " + name);
            // Git may check files out with Windows line endings; the checksum must not depend on that.
            return new String(in.readAllBytes(), StandardCharsets.UTF_8).replace("\r\n", "\n");
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static String sha256(String s) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
