package com.tcleaner.dashboard.web;

import java.nio.file.Path;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;
import static org.junit.jupiter.api.Assertions.*;

class MassCompensationServiceTest {
    @TempDir Path temp;
    JdbcTemplate db;
    MassCompensationService service;
    TransactionTemplate tx;
    private static final long DAY = 86400;
    @BeforeEach void setup() {
        var source = new DriverManagerDataSource("jdbc:sqlite:" + temp.resolve("test.db"));
        db = new JdbcTemplate(source);
        tx = new TransactionTemplate(new DataSourceTransactionManager(source));
        db.execute("CREATE TABLE export_premium(owner INTEGER PRIMARY KEY)");
        db.execute("CREATE TABLE bot_users(bot_user_id INTEGER PRIMARY KEY, username TEXT)");
        db.execute("CREATE TABLE recap_orders(id TEXT PRIMARY KEY,owner INTEGER,created INTEGER,expires INTEGER,quota INTEGER,contract_charge TEXT,charge TEXT,refunded INTEGER)");
        db.execute("CREATE TABLE recap_checkouts(first_charge TEXT,replaces_charge TEXT,owner INTEGER)");
        db.execute("CREATE TABLE recap_adjustments(order_id TEXT)");
        db.execute("CREATE TABLE recap_grants(id TEXT PRIMARY KEY,owner INTEGER,expires INTEGER,quota INTEGER,remaining INTEGER,plan_id TEXT,revoked INTEGER,full_history INTEGER)");
        db.execute("CREATE TABLE recap_compensation_incidents(id TEXT PRIMARY KEY,starts INTEGER,ends INTEGER,actor TEXT)");
        db.execute("CREATE TABLE recap_compensation_awards(incident_id TEXT,owner INTEGER,grant_id TEXT,amount INTEGER,created INTEGER,PRIMARY KEY(incident_id,owner))");
        service = new MassCompensationService(db);
    }
    void order(String id, long owner, long start, long end, int quota, String contract) {
        db.update("INSERT INTO recap_orders VALUES(?,?,?,?,?,?,?,0)", id,owner,start,end,quota,contract,id);
    }
    @Test void replacementAndIdempotentIssue() {
        long start = 1_600_000_000L;
        order("old",1,start,start+30*DAY,320,"old");
        order("new",1,start+2*DAY,start+32*DAY,1100,"new");
        db.update("INSERT INTO recap_checkouts VALUES('new','old',1)");
        var request = new MassCompensationService.Request("outage",start,start+5*DAY);
        assertEquals(263, service.preview(request).awards().get(0).amount());
        tx.executeWithoutResult(status -> service.issue(request, service.preview(request), "admin"));
        tx.executeWithoutResult(status -> service.issue(request, service.preview(request), "admin"));
        assertEquals(1, db.queryForObject("SELECT COUNT(*) FROM recap_grants",Integer.class));
        assertEquals(263, db.queryForObject("SELECT remaining FROM recap_grants",Integer.class));
        assertEquals(2_592_000, db.queryForObject("SELECT g.expires-a.created FROM recap_grants g JOIN recap_compensation_awards a ON a.grant_id=g.id",Integer.class));
    }
    @Test void ambiguousHistoryAndGodModeAreExcluded() {
        long start = 1_600_000_000L;
        order("old",1,start,start+30*DAY,320,"old");
        db.update("INSERT INTO recap_adjustments VALUES('old')");
        order("god",2,start,start+30*DAY,320,"god");
        db.update("INSERT INTO export_premium VALUES(2)");
        var request = new MassCompensationService.Request("outage",start,start+2*DAY);
        assertEquals(1, service.preview(request).warnings().size());
        tx.executeWithoutResult(status -> service.issue(request, service.preview(request), "admin"));
        assertEquals(0, db.queryForObject("SELECT COUNT(*) FROM recap_grants",Integer.class));
    }
    @Test void expiredReplacementStillCutsOffOldOrder() {
        long start = 1_600_000_000L;
        order("old",1,start,start+30*DAY,320,"old");
        order("new",1,start+2*DAY,start+5*DAY,1100,"new");
        db.update("INSERT INTO recap_checkouts VALUES('new','old',1)");
        var preview = service.preview(new MassCompensationService.Request("later",start+10*DAY,start+12*DAY));
        assertTrue(preview.awards().isEmpty());
    }
    @Test void stalePreviewIsRejected() {
        long start = 1_600_000_000L;
        order("old",1,start,start+30*DAY,320,"old");
        var request = new MassCompensationService.Request("outage",start,start+2*DAY);
        var expected = service.preview(request);
        db.update("UPDATE recap_orders SET quota=1100");
        assertThrows(IllegalStateException.class, () -> tx.executeWithoutResult(status -> service.issue(request, expected, "admin")));
        assertEquals(0, db.queryForObject("SELECT COUNT(*) FROM recap_grants",Integer.class));
    }
    @Test void godFlagOnlyExcludesUnlimitedAfterMigration() {
        long start = 1_600_000_000L;
        db.execute("ALTER TABLE export_premium ADD COLUMN god_mode INTEGER NOT NULL DEFAULT 0");
        db.update("INSERT INTO export_premium VALUES(1,0),(2,1)");
        db.update("INSERT INTO bot_users VALUES(1,'alice')");
        order("history",1,start,start+30*DAY,320,"history");
        order("god",2,start,start+30*DAY,320,"god");
        var preview = service.preview(new MassCompensationService.Request("incident",start,start+DAY));
        assertEquals(1, preview.awards().size());
        assertEquals("alice", preview.awards().get(0).username());
    }
    @Test void rollbackAndChangedIncident() {
        long start = 1_600_000_000L;
        order("old",1,start,start+30*DAY,320,"old");
        var request = new MassCompensationService.Request("outage",start,start+2*DAY);
        assertThrows(IllegalStateException.class, () -> tx.executeWithoutResult(status -> {
            service.issue(request, service.preview(request), "admin");
            throw new IllegalStateException("interrupted");
        }));
        assertEquals(0, db.queryForObject("SELECT COUNT(*) FROM recap_grants",Integer.class));
        tx.executeWithoutResult(status -> service.issue(request, service.preview(request), "admin"));
        assertThrows(IllegalArgumentException.class, () -> tx.executeWithoutResult(status ->
                service.issue(new MassCompensationService.Request("outage",start,start+3*DAY), service.preview(new MassCompensationService.Request("outage",start,start+3*DAY)), "admin")));
    }
}
