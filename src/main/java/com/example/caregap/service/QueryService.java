package com.example.caregap.service;

import com.example.caregap.domain.Merge;
import com.example.caregap.domain.MemberData;
import com.example.caregap.store.Repo;
import com.example.caregap.store.Repo.ClaimRow;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.*;

@Service
public class QueryService {
    private final Repo repo;
    private final JdbcTemplate jdbc;
    private final ObjectMapper mapper;

    public QueryService(Repo repo, ObjectMapper mapper) {
        this.repo = repo; this.jdbc = repo.jdbc(); this.mapper = mapper;
    }

    // ---------------------------------------------------------------- consolidated member view
    public Map<String, Object> memberView(String tenant, String memberId) {
        MemberData m = repo.findMember(tenant, memberId);
        if (m == null) return null;
        Map<String, Object> v = new LinkedHashMap<>();
        v.put("member_id", m.memberId); v.put("tenant_id", tenant);
        Map<String, Object> demo = new LinkedHashMap<>();
        demo.put("first_name", m.firstName); demo.put("last_name", m.lastName); demo.put("sex", m.sex);
        demo.put("birth_year", m.birthYear); demo.put("preferred_language", m.preferredLanguage); demo.put("phone", m.phone);
        v.put("demographics", demo);
        v.put("care_manager", m.careManager); v.put("risk_level", m.riskLevel);
        Map<String, Object> gaps = new LinkedHashMap<>();
        gaps.put("open", m.effectiveGaps); gaps.put("closed_by_claims", m.closedGaps);
        gaps.put("open_in_source_snapshot", m.sourceOpenGaps);
        v.put("care_gaps", gaps);
        List<Map<String, Object>> claims = new ArrayList<>();
        for (ClaimRow c : repo.claimsFor(tenant, memberId)) {
            Map<String, Object> cm = new LinkedHashMap<>();
            cm.put("code", c.claim().code()); cm.put("service_date", c.claim().serviceDate());
            cm.put("received_date", c.claim().receivedDate()); cm.put("note", c.claim().note());
            cm.put("status", c.status()); cm.put("reason", c.reason());
            claims.add(cm);
        }
        v.put("supporting_claims", claims);
        Map<String, Object> contact = new LinkedHashMap<>();
        Map<String, Object> prefs = new LinkedHashMap<>();
        prefs.put("phone", m.prefPhone); prefs.put("sms", m.prefSms); prefs.put("do_not_contact", m.doNotContact);
        contact.put("prefs", prefs); contact.put("suppressed", m.suppressed);
        contact.put("suppression_reasons", m.suppressionReasons); contact.put("contactable", m.contactable);
        contact.put("last_contact_at", m.lastContactAt); contact.put("last_contact_outcome", m.lastContactOutcome);
        v.put("contact", contact);
        v.put("deceased_date", m.deceasedDate);
        Map<String, Object> ts = new LinkedHashMap<>();
        ts.put("snapshot_date", m.snapshotDate); ts.put("record_event_ts", m.eventTs);
        ts.put("last_contact_at", m.lastContactAt); ts.put("last_claim_received", m.lastClaimReceived);
        v.put("timestamps", ts);
        v.put("data_quality_warnings", m.warnings);
        return v;
    }

    // ---------------------------------------------------------------- search
    private static String likeEscape(String s) {
        return s.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_");
    }

    public Map<String, Object> searchByCareManager(String tenant, String q, int limit, int offset) {
        String pattern = "%" + likeEscape(Merge.normText(q)) + "%";
        Long total = jdbc.queryForObject("SELECT COUNT(*) FROM members WHERE tenant_id = ? AND care_manager_norm LIKE ? ESCAPE '\\'",
                Long.class, tenant, pattern);
        List<MemberData> rows = jdbc.query("SELECT * FROM members WHERE tenant_id = ? AND care_manager_norm LIKE ? ESCAPE '\\' "
                + "ORDER BY member_id LIMIT ? OFFSET ?", Repo.MEMBER_MAPPER, tenant, pattern, limit, offset);
        List<Map<String, Object>> res = new ArrayList<>();
        for (MemberData m : rows) {
            Map<String, Object> r = new LinkedHashMap<>();
            r.put("member_id", m.memberId); r.put("name", m.firstName + " " + m.lastName);
            r.put("care_manager", m.careManager); r.put("risk_level", m.riskLevel);
            r.put("open_gaps", m.effectiveGaps); r.put("suppressed", m.suppressed);
            r.put("contactable", m.contactable); r.put("warnings", m.warnings);
            res.add(r);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("query", q); out.put("total", total); out.put("limit", limit); out.put("offset", offset);
        out.put("results", res);
        return out;
    }

    public List<Map<String, Object>> careManagers(String tenant) {
        return jdbc.query("SELECT care_manager, care_manager_norm, COUNT(*) AS n FROM members WHERE tenant_id = ? "
                + "GROUP BY care_manager, care_manager_norm ORDER BY care_manager", (rs, i) -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("name", rs.getString(1)); m.put("norm", rs.getString(2)); m.put("members", rs.getLong(3));
            return m;
        }, tenant);
    }

    /** Exact normalised match, else a unique partial match. Returns {norm, display, candidates}. */
    public Map<String, Object> resolveCareManager(String tenant, String name) {
        String n = Merge.normText(name);
        List<Map<String, Object>> cms = careManagers(tenant);
        for (Map<String, Object> c : cms) if (n.equals(c.get("norm"))) return Map.of("norm", c.get("norm"), "display", c.get("name"));
        List<Map<String, Object>> part = cms.stream().filter(c -> !n.isEmpty() && c.get("norm") != null && c.get("norm").toString().contains(n)).toList();
        if (part.size() == 1) return Map.of("norm", part.get(0).get("norm"), "display", part.get(0).get("name"));
        return Map.of("candidates", part.stream().map(c -> c.get("name")).toList());
    }

    // ---------------------------------------------------------------- worklist
    public String maxSnapshot(String tenant) {
        return jdbc.queryForObject("SELECT MAX(snapshot_date) FROM members WHERE tenant_id = ?", String.class, tenant);
    }

    /**
     * Priority: risk (Very High > High > Moderate > Low), then more open gaps, then longest since last
     * contact (never contacted first), then member_id for determinism.
     */
    public Map<String, Object> worklist(String tenant, String cmNorm, String display, String asOf, int limit) {
        String base = "FROM members WHERE tenant_id = ? AND care_manager_norm = ? AND suppressed = FALSE AND gap_count > 0 ";
        List<MemberData> rows = jdbc.query("SELECT * " + base + "AND contactable = TRUE "
                + "ORDER BY risk_rank DESC, gap_count DESC, CASE WHEN last_contact_at IS NULL THEN 0 ELSE 1 END, "
                + "last_contact_at ASC, member_id LIMIT ?", Repo.MEMBER_MAPPER, tenant, cmNorm, limit);
        Long total = jdbc.queryForObject("SELECT COUNT(*) " + base + "AND contactable = TRUE", Long.class, tenant, cmNorm);
        List<MemberData> blocked = jdbc.query("SELECT * " + base + "AND contactable = FALSE ORDER BY risk_rank DESC, member_id LIMIT ?",
                Repo.MEMBER_MAPPER, tenant, cmNorm, limit);
        String ms = maxSnapshot(tenant);
        String ref = (asOf != null ? asOf : (ms != null ? ms : ""));
        List<Map<String, Object>> items = new ArrayList<>();
        int rank = 1;
        for (MemberData m : rows) {
            Long days = daysSince(m.lastContactAt, ref);
            Map<String, Object> it = new LinkedHashMap<>();
            it.put("rank", rank++); it.put("member_id", m.memberId); it.put("name", m.firstName + " " + m.lastName);
            it.put("risk_level", m.riskLevel); it.put("open_gaps", m.effectiveGaps); it.put("gap_count", m.gapCount);
            it.put("last_contact_at", m.lastContactAt); it.put("days_since_contact", days);
            it.put("last_contact_outcome", m.lastContactOutcome); it.put("phone", m.phone);
            it.put("preferred_language", m.preferredLanguage);
            List<String> ch = new ArrayList<>();
            if (m.prefPhone) ch.add("phone");
            if (m.prefSms) ch.add("sms");
            it.put("allowed_channels", ch);
            it.put("why", m.riskLevel + " risk; " + m.gapCount + " open gap(s); "
                    + (m.lastContactAt == null ? "never contacted" : "last contact " + days + "d ago"));
            it.put("warnings", m.warnings);
            items.add(it);
        }
        List<Map<String, Object>> fix = new ArrayList<>();
        for (MemberData m : blocked) {
            Map<String, Object> b = new LinkedHashMap<>();
            b.put("member_id", m.memberId); b.put("risk_level", m.riskLevel);
            b.put("open_gaps", m.effectiveGaps); b.put("warnings", m.warnings);
            fix.add(b);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("care_manager", display); out.put("as_of", ref.length() >= 10 ? ref.substring(0, 10) : ref);
        out.put("total_actionable", total); out.put("items", items); out.put("needs_data_fix", fix);
        return out;
    }

    private static Long daysSince(String ts, String ref) {
        if (ts == null || ref == null || ref.length() < 10) return null;
        return ChronoUnit.DAYS.between(LocalDate.parse(ts.substring(0, 10)), LocalDate.parse(ref.substring(0, 10)));
    }

    // ---------------------------------------------------------------- admin
    @SuppressWarnings("unchecked")
    public Map<String, Object> status(String tenant) {
        Map<String, Object> counts = new LinkedHashMap<>();
        counts.put("members", count("SELECT COUNT(*) FROM members WHERE tenant_id = ?", tenant));
        counts.put("claims", count("SELECT COUNT(*) FROM claims WHERE tenant_id = ?", tenant));
        counts.put("raw_records", count("SELECT COUNT(*) FROM ingest_records WHERE tenant_id = ?", tenant));
        counts.put("ingest_runs", count("SELECT COUNT(*) FROM ingest_runs WHERE tenant_id = ?", tenant));
        counts.put("suppressed_members", count("SELECT COUNT(*) FROM members WHERE tenant_id = ? AND suppressed = TRUE", tenant));
        counts.put("members_with_open_gaps", count("SELECT COUNT(*) FROM members WHERE tenant_id = ? AND gap_count > 0", tenant));
        counts.put("members_with_warnings", count("SELECT COUNT(*) FROM members WHERE tenant_id = ? AND warnings <> ''", tenant));
        Map<String, Object> byStatus = new LinkedHashMap<>();
        jdbc.query("SELECT status, COUNT(*) FROM claims WHERE tenant_id = ? GROUP BY status ORDER BY status",
                rs -> { byStatus.put(rs.getString(1), rs.getLong(2)); }, tenant);
        List<Map<String, Object>> last = jdbc.query("SELECT started_at, source, file, counts FROM ingest_runs WHERE tenant_id = ? "
                + "ORDER BY id DESC LIMIT 1", (rs, i) -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("at", rs.getTimestamp(1).toInstant().toString()); m.put("source", rs.getString(2));
            m.put("file", rs.getString(3));
            try { m.put("counts", mapper.readValue(rs.getString(4), Map.class)); } catch (Exception e) { m.put("counts", rs.getString(4)); }
            return m;
        }, tenant);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("tenant", tenant); out.put("counts", counts); out.put("claims_by_status", byStatus);
        out.put("last_ingest", last.isEmpty() ? null : last.get(0));
        out.put("care_managers", careManagers(tenant));
        return out;
    }

    private long count(String sql, String tenant) {
        Long n = jdbc.queryForObject(sql, Long.class, tenant);
        return n == null ? 0 : n;
    }
}
