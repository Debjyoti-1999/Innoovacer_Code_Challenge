package com.example.caregap;

import com.example.caregap.service.IngestService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest
class IdempotencyTest {
    @Autowired IngestService ingest;
    @Autowired JdbcTemplate jdbc;

    private long n(String table, String tenant) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM " + table + " WHERE tenant_id = ?", Long.class, tenant);
    }

    private String snapshot(String tenant) {
        StringBuilder sb = new StringBuilder();
        for (Map<String, Object> row : jdbc.queryForList("SELECT * FROM members WHERE tenant_id = ? ORDER BY member_id", tenant)) {
            row.remove("UPDATED_AT"); row.remove("updated_at");
            sb.append(row).append('\n');
        }
        for (Map<String, Object> row : jdbc.queryForList("SELECT member_id, code, status, reason FROM claims WHERE tenant_id = ? ORDER BY dedup_key", tenant))
            sb.append(row).append('\n');
        return sb.toString();
    }

    @Test void replayChangesNothing() throws Exception {
        String t = "idem-tenant";
        ingest.ingestDirectory(t, "./data");
        long members = n("members", t), claims = n("claims", t), raw = n("ingest_records", t);
        String snap = snapshot(t);
        assertTrue(members >= 100); assertEquals(8, claims);
        for (int i = 0; i < 2; i++) {
            List<Map<String, Object>> res = ingest.ingestDirectory(t, "./data");
            for (Map<String, Object> r : res) assertEquals(0, r.get("new_payloads"));
        }
        assertEquals(members, n("members", t));
        assertEquals(claims, n("claims", t));
        assertEquals(raw, n("ingest_records", t));
        assertEquals(snap, snapshot(t));
    }

    @Test void sampleClaimsAreApplied() throws Exception {
        String t = "claims-tenant";
        ingest.ingestDirectory(t, "./data");
        assertEquals("COL-E", jdbc.queryForObject("SELECT closed_gaps FROM members WHERE tenant_id=? AND member_id=?", String.class, t, "SYN-M-904989"));
        assertEquals("", jdbc.queryForObject("SELECT closed_gaps FROM members WHERE tenant_id=? AND member_id=?", String.class, t, "SYN-M-492026"));
    }

    @Test void tenantsAreIsolated() throws Exception {
        ingest.ingestDirectory("iso-a", "./data");
        assertEquals(0, n("members", "iso-b"));
    }
}
