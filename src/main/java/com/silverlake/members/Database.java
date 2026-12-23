package com.silverlake.members;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;

import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;

public final class Database implements AutoCloseable {
    private final HikariDataSource dataSource;

    public Database(String configuredUrl) {
        HikariConfig config = new HikariConfig();
        String url = configuredUrl;
        if (url.startsWith("postgres://") || url.startsWith("postgresql://")) {
            URI uri = URI.create(url.replaceFirst("^postgres://", "https://").replaceFirst("^postgresql://", "https://"));
            String[] userInfo = uri.getUserInfo() == null ? new String[0] : uri.getUserInfo().split(":", 2);
            String path = uri.getRawPath() == null ? "/" : uri.getRawPath();
            String query = uri.getRawQuery() == null ? "" : "?" + uri.getRawQuery();
            url = "jdbc:postgresql://" + uri.getHost() + (uri.getPort() < 0 ? "" : ":" + uri.getPort()) + path + query;
            if (userInfo.length > 0) config.setUsername(URLDecoder.decode(userInfo[0], StandardCharsets.UTF_8));
            if (userInfo.length > 1) config.setPassword(URLDecoder.decode(userInfo[1], StandardCharsets.UTF_8));
            if (!query.toLowerCase().contains("sslmode=")) url += (query.isEmpty() ? "?" : "&") + "sslmode=require";
        }
        config.setJdbcUrl(url);
        config.setMaximumPoolSize(Integer.parseInt(System.getenv().getOrDefault("DB_POOL_SIZE", "8")));
        config.setMinimumIdle(1);
        config.setPoolName("silver-lake-db");
        this.dataSource = new HikariDataSource(config);
    }

    public Connection connection() throws SQLException {
        return dataSource.getConnection();
    }

    public void initialize() throws SQLException {
        try (Connection connection = connection(); Statement statement = connection.createStatement()) {
            String primaryKey = dataSource.getJdbcUrl().startsWith("jdbc:sqlite") ? "INTEGER PRIMARY KEY AUTOINCREMENT" : "BIGSERIAL PRIMARY KEY";
            statement.executeUpdate("CREATE TABLE IF NOT EXISTS source_events (id " + primaryKey + ", tenant_id VARCHAR(100) NOT NULL, source VARCHAR(100) NOT NULL, source_record_id VARCHAR(200) NOT NULL, event_time_ms BIGINT NOT NULL, member_key VARCHAR(200) NOT NULL, payload TEXT NOT NULL, UNIQUE(tenant_id, source, source_record_id, event_time_ms))");
            statement.executeUpdate("CREATE TABLE IF NOT EXISTS golden_members (id " + primaryKey + ", tenant_id VARCHAR(100) NOT NULL, member_key VARCHAR(200) NOT NULL, event_time_ms BIGINT NOT NULL, payload TEXT NOT NULL, search_text TEXT NOT NULL, care_manager_id VARCHAR(200), open_gap_count INTEGER NOT NULL DEFAULT 0, risk_tier VARCHAR(32) NOT NULL DEFAULT 'low', last_contact_ms BIGINT, preferred_language VARCHAR(32), appointment_within_14_days INTEGER NOT NULL DEFAULT 0, do_not_contact INTEGER NOT NULL DEFAULT 0, enrollment_status VARCHAR(64), UNIQUE(tenant_id, member_key))");
            statement.executeUpdate("CREATE INDEX IF NOT EXISTS idx_member_tenant_key ON golden_members(tenant_id, member_key)");
            statement.executeUpdate("CREATE INDEX IF NOT EXISTS idx_member_worklist ON golden_members(tenant_id, care_manager_id, open_gap_count, risk_tier, last_contact_ms)");
            statement.executeUpdate("CREATE TABLE IF NOT EXISTS claim_events (id " + primaryKey + ", tenant_id VARCHAR(100) NOT NULL, source VARCHAR(100) NOT NULL, claim_id VARCHAR(200) NOT NULL, member_key VARCHAR(200), payload TEXT NOT NULL, UNIQUE(tenant_id, source, claim_id))");
            statement.executeUpdate("CREATE TABLE IF NOT EXISTS outcomes (id " + primaryKey + ", tenant_id VARCHAR(100) NOT NULL, member_key VARCHAR(200) NOT NULL, care_manager_id VARCHAR(200) NOT NULL, outcome VARCHAR(100) NOT NULL, occurred_at_ms BIGINT NOT NULL, details TEXT NOT NULL)");
            statement.executeUpdate("CREATE INDEX IF NOT EXISTS idx_outcomes_tenant_time ON outcomes(tenant_id, occurred_at_ms)");
            statement.executeUpdate("CREATE TABLE IF NOT EXISTS ingest_runs (id " + primaryKey + ", tenant_id VARCHAR(100) NOT NULL, source VARCHAR(100) NOT NULL, accepted INTEGER NOT NULL, duplicates INTEGER NOT NULL, rejected INTEGER NOT NULL, completed_at_ms BIGINT NOT NULL)");
        }
    }

    public void check() throws SQLException {
        try (Connection connection = connection(); Statement statement = connection.createStatement()) {
            statement.executeQuery("SELECT 1").close();
        }
    }

    public HikariDataSource dataSource() {
        return dataSource;
    }

    @Override
    public void close() {
        dataSource.close();
    }
}
