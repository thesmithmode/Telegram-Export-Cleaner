package com.tcleaner.dashboard.web;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

final class CompensationDatabase extends DriverManagerDataSource {
    private int connections;

    CompensationDatabase(Path directory) {
        super("jdbc:sqlite:" + directory.resolve("test.db"));
        var db = new JdbcTemplate(this);
        db.execute("CREATE TABLE export_premium(owner INTEGER PRIMARY KEY)");
        db.execute("CREATE TABLE bot_users(bot_user_id INTEGER PRIMARY KEY, username TEXT)");
        db.execute("CREATE TABLE recap_orders(id TEXT PRIMARY KEY,owner INTEGER,created INTEGER,expires INTEGER,quota INTEGER,contract_charge TEXT,charge TEXT,refunded INTEGER)");
        db.execute("CREATE TABLE recap_checkouts(first_charge TEXT,replaces_charge TEXT,owner INTEGER)");
        db.execute("CREATE TABLE recap_adjustments(order_id TEXT,refunded INTEGER NOT NULL DEFAULT 0)");
        db.execute("CREATE TABLE recap_grants(id TEXT PRIMARY KEY,owner INTEGER,expires INTEGER,quota INTEGER,remaining INTEGER,plan_id TEXT,revoked INTEGER,full_history INTEGER)");
        db.execute("CREATE TABLE recap_compensation_incidents(id TEXT PRIMARY KEY,starts INTEGER,ends INTEGER,actor TEXT,created INTEGER DEFAULT (unixepoch()))");
        db.execute("CREATE TABLE recap_compensation_awards(incident_id TEXT,owner INTEGER,grant_id TEXT,amount INTEGER,created INTEGER,PRIMARY KEY(incident_id,owner))");
    }

    @Override
    public Connection getConnection() throws SQLException {
        Connection connection = super.getConnection();
        connections++;
        return connection;
    }

    int connections() {
        return connections;
    }
}
