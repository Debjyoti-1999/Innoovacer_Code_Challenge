package com.example.caregap;

import com.example.caregap.service.IngestService;
import com.example.caregap.service.QueryService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.web.servlet.MockMvc;

import java.util.*;

import static com.example.caregap.Fixtures.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest
@AutoConfigureMockMvc
class PriorityTest {
    @Autowired IngestService ingest;
    @Autowired QueryService queries;
    @Autowired MockMvc mvc;

    private static final Map<String, Object> DNC = new LinkedHashMap<>(Map.of("phone", true, "sms", true, "do_not_contact", true));

    @SuppressWarnings("unchecked")
    private void build(String t) {
        ingest.ingestMembers(t, page("2026-12-11",
                member("LOW1", "risk_level", "Low", "open_gaps", List.of("EED", "COL-E", "BCS-E")),
                member("HIGH_1GAP", "risk_level", "High", "last_contact_at", "2026-09-01T10:00:00Z"),
                member("HIGH_2GAP_RECENT", "risk_level", "High", "open_gaps", List.of("EED", "COL-E"), "last_contact_at", "2026-12-01T10:00:00Z"),
                member("HIGH_2GAP_OLD", "risk_level", "High", "open_gaps", List.of("EED", "COL-E"), "last_contact_at", "2026-08-01T10:00:00Z"),
                member("HIGH_2GAP_NEVER", "risk_level", "High", "open_gaps", List.of("EED", "COL-E")),
                member("VH", "risk_level", "Very High"),
                member("DNC", "risk_level", "Very High", "contact_prefs", DNC),
                member("DEAD", "risk_level", "Very High", "deceased_date", "2026-11-07"),
                member("NOGAPS", "risk_level", "Very High", "open_gaps", List.of()),
                member("BADPHONE", "risk_level", "Very High", "phone", "N/A"),
                member("WRONGNUM", "risk_level", "Very High", "last_contact_outcome", "wrong_number"),
                member("OTHERCM", "risk_level", "Very High", "care_manager", "Jackson D.")), "test");
    }

    @SuppressWarnings("unchecked")
    private List<String> ids(Map<String, Object> w) {
        List<String> out = new ArrayList<>();
        for (Map<String, Object> i : (List<Map<String, Object>>) w.get("items")) out.add((String) i.get("member_id"));
        return out;
    }

    @Test void orderIsRiskThenGapsThenStaleness() {
        build("prio-1");
        Map<String, Object> w = queries.worklist("prio-1", "dube n.", "Dube N.", null, 50);
        assertEquals(List.of("VH", "HIGH_2GAP_NEVER", "HIGH_2GAP_OLD", "HIGH_2GAP_RECENT", "HIGH_1GAP", "LOW1"), ids(w));
    }

    @SuppressWarnings("unchecked")
    @Test void suppressedExcludedUncontactableSurfaced() {
        build("prio-2");
        Map<String, Object> w = queries.worklist("prio-2", "dube n.", "Dube N.", null, 50);
        List<String> ids = ids(w);
        for (String x : List.of("DNC", "DEAD", "NOGAPS", "OTHERCM")) assertFalse(ids.contains(x), x);
        Set<String> fix = new HashSet<>();
        for (Map<String, Object> b : (List<Map<String, Object>>) w.get("needs_data_fix")) fix.add((String) b.get("member_id"));
        assertEquals(Set.of("BADPHONE", "WRONGNUM"), fix);
    }

    @Test void closedGapRemovesFromWorklist() {
        build("prio-3");
        ingest.ingestClaims("prio-3", claims(claim("VH", "EED", "2026-12-13", "2026-12-16", "closes_gap")), "test");
        assertFalse(ids(queries.worklist("prio-3", "dube n.", "Dube N.", null, 50)).contains("VH"));
    }

    @Test void apiEndpoints() throws Exception {
        ingest.ingestMembers("api-t", page("2026-12-11", member("Z1", "care_manager", "Engström K.")), "test");
        mvc.perform(get("/v1/members").param("care_manager", "engstrom").header("X-Tenant-ID", "api-t"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.total").value(1));
        mvc.perform(get("/v1/care-managers/Engstrom K./worklist").header("X-Tenant-ID", "api-t"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.items[0].member_id").value("Z1"));
        mvc.perform(get("/v1/members/Z1").header("X-Tenant-ID", "other-tenant")).andExpect(status().isNotFound());
        mvc.perform(get("/v1/members/Z1").header("X-Tenant-ID", "api-t")).andExpect(status().isOk())
                .andExpect(jsonPath("$.demographics").exists()).andExpect(jsonPath("$.care_gaps").exists())
                .andExpect(jsonPath("$.supporting_claims").exists()).andExpect(jsonPath("$.timestamps").exists())
                .andExpect(jsonPath("$.data_quality_warnings").exists());
        mvc.perform(get("/healthz")).andExpect(status().isOk());
        mvc.perform(get("/readyz")).andExpect(status().isOk());
        mvc.perform(get("/admin").header("X-Tenant-ID", "api-t")).andExpect(status().isOk());
    }
}
