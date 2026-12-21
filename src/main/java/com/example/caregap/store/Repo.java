package com.example.caregap.store;

import com.example.caregap.domain.Claim;
import com.example.caregap.domain.MemberData;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.*;

/** All SQL lives here. Portable between PostgreSQL and H2 (PostgreSQL mode). */
@Repository
public class Repo {
    public record ClaimRow(long id, Claim claim, String status, String reason) {}
    public record RawRow(String memberId, String hash, String key, String eventTs, String payloadJson) {}

    private final JdbcTemplate jdbc;
    private final NamedParameterJdbcTemplate named;

    public Repo(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
        this.named = new NamedParameterJdbcTemplate(jdbc);
    }

    // ---- list <-> text helpers (codes never contain commas) ----
    public static String join(List<String> l) { return l == null ? "" : String.join(",", l); }
    public static List<String> split(String s) {
        return (s == null || s.isEmpty()) ? new ArrayList<>() : new ArrayList<>(Arrays.asList(s.split(",")));
    }

    // ---- raw landing table / idempotency guard ----
    public Set<String> existingKeys(String tenant, Collection<String> keys) {
        Set<String> found = new HashSet<>();
        List<String> all = new ArrayList<>(keys);
        for (int i = 0; i < all.size(); i += 500) {
            List<String> chunk = all.subList(i, Math.min(i + 500, all.size()));
            found.addAll(named.queryForList(
                    "SELECT dedup_key FROM ingest_records WHERE tenant_id = :t AND dedup_key IN (:k)",
                    new MapSqlParameterSource("t", tenant).addValue("k", chunk), String.class));
        }
        return found;
    }

    /** Batch insert; the UNIQUE(tenant_id, dedup_key) constraint is the final guard against races. */
    public void insertRaw(String tenant, String source, List<RawRow> rows) {
        jdbc.batchUpdate("INSERT INTO ingest_records (tenant_id, source, member_id, payload_hash, dedup_key, event_ts, payload) "
                        + "VALUES (?,?,?,?,?,?,?)",
                rows, 500, (ps, r) -> {
                    ps.setString(1, tenant); ps.setString(2, source); ps.setString(3, r.memberId());
                    ps.setString(4, r.hash()); ps.setString(5, r.key()); ps.setString(6, r.eventTs());
                    ps.setString(7, r.payloadJson());
                });
    }

    // ---- members ----
    private static MemberData map(ResultSet rs, int n) throws SQLException {
        MemberData m = new MemberData();
        m.memberId = rs.getString("member_id"); m.firstName = rs.getString("first_name");
        m.lastName = rs.getString("last_name"); m.sex = rs.getString("sex");
        int by = rs.getInt("birth_year"); m.birthYear = rs.wasNull() ? null : by;
        m.preferredLanguage = rs.getString("preferred_language"); m.phone = rs.getString("phone");
        m.careManager = rs.getString("care_manager"); m.careManagerNorm = rs.getString("care_manager_norm");
        m.riskLevel = rs.getString("risk_level"); m.riskRank = rs.getInt("risk_rank");
        m.sourceOpenGaps = split(rs.getString("source_open_gaps"));
        m.lastContactAt = rs.getString("last_contact_at"); m.lastContactOutcome = rs.getString("last_contact_outcome");
        m.prefPhone = rs.getBoolean("pref_phone"); m.prefSms = rs.getBoolean("pref_sms");
        m.doNotContact = rs.getBoolean("do_not_contact");
        m.deceasedDate = rs.getString("deceased_date"); m.snapshotDate = rs.getString("snapshot_date");
        m.eventTs = rs.getString("event_ts"); m.payloadHash = rs.getString("payload_hash");
        m.mergeFlags = split(rs.getString("merge_flags"));
        m.effectiveGaps = split(rs.getString("effective_gaps")); m.closedGaps = split(rs.getString("closed_gaps"));
        m.gapCount = rs.getInt("gap_count"); m.suppressed = rs.getBoolean("suppressed");
        m.suppressionReasons = split(rs.getString("suppression_reasons"));
        m.contactable = rs.getBoolean("contactable"); m.warnings = split(rs.getString("warnings"));
        m.lastClaimReceived = rs.getString("last_claim_received");
        return m;
    }
    public static final org.springframework.jdbc.core.RowMapper<MemberData> MEMBER_MAPPER = Repo::map;

    public MemberData findMember(String tenant, String memberId) {
        List<MemberData> l = jdbc.query("SELECT * FROM members WHERE tenant_id = ? AND member_id = ?",
                MEMBER_MAPPER, tenant, memberId);
        return l.isEmpty() ? null : l.get(0);
    }

    /** Update, and insert if no row was touched. */
    public void saveMember(String tenant, MemberData m) {
        Object[] a = {m.firstName, m.lastName, m.sex, m.birthYear, m.preferredLanguage, m.phone, m.careManager,
                m.careManagerNorm, m.riskLevel, m.riskRank, join(m.sourceOpenGaps), m.lastContactAt,
                m.lastContactOutcome, m.prefPhone, m.prefSms, m.doNotContact, m.deceasedDate, m.snapshotDate,
                m.eventTs, m.payloadHash, join(m.mergeFlags), join(m.effectiveGaps), join(m.closedGaps),
                m.gapCount, m.suppressed, join(m.suppressionReasons), m.contactable, join(m.warnings),
                m.lastClaimReceived, Timestamp.from(Instant.now())};
        Object[] withKey = Arrays.copyOf(a, a.length + 2);
        withKey[a.length] = tenant; withKey[a.length + 1] = m.memberId;
        int n = jdbc.update("UPDATE members SET first_name=?, last_name=?, sex=?, birth_year=?, preferred_language=?, phone=?, "
                + "care_manager=?, care_manager_norm=?, risk_level=?, risk_rank=?, source_open_gaps=?, last_contact_at=?, "
                + "last_contact_outcome=?, pref_phone=?, pref_sms=?, do_not_contact=?, deceased_date=?, snapshot_date=?, "
                + "event_ts=?, payload_hash=?, merge_flags=?, effective_gaps=?, closed_gaps=?, gap_count=?, suppressed=?, "
                + "suppression_reasons=?, contactable=?, warnings=?, last_claim_received=?, updated_at=? "
                + "WHERE tenant_id=? AND member_id=?", withKey);
        if (n == 0) {
            Object[] ins = new Object[a.length + 2];
            ins[0] = tenant; ins[1] = m.memberId;
            System.arraycopy(a, 0, ins, 2, a.length);
            jdbc.update("INSERT INTO members (tenant_id, member_id, first_name, last_name, sex, birth_year, preferred_language, "
                    + "phone, care_manager, care_manager_norm, risk_level, risk_rank, source_open_gaps, last_contact_at, "
                    + "last_contact_outcome, pref_phone, pref_sms, do_not_contact, deceased_date, snapshot_date, event_ts, "
                    + "payload_hash, merge_flags, effective_gaps, closed_gaps, gap_count, suppressed, suppression_reasons, "
                    + "contactable, warnings, last_claim_received, updated_at) VALUES (" + "?,".repeat(31) + "?)", ins);
        }
    }

    // ---- claims ----
    public void insertClaim(String tenant, Claim c, String key) {
        jdbc.update("INSERT INTO claims (tenant_id, member_id, code, service_date, received_date, note, dedup_key) "
                + "VALUES (?,?,?,?,?,?,?)", tenant, c.memberId(), c.code(), c.serviceDate(), c.receivedDate(), c.note(), key);
    }

    public List<ClaimRow> claimsFor(String tenant, String memberId) {
        return jdbc.query("SELECT * FROM claims WHERE tenant_id = ? AND member_id = ? ORDER BY received_date, id",
                (rs, n) -> new ClaimRow(rs.getLong("id"),
                        new Claim(rs.getString("member_id"), rs.getString("code"), rs.getString("service_date"),
                                rs.getString("received_date"), rs.getString("note")),
                        rs.getString("status"), rs.getString("reason")), tenant, memberId);
    }

    public void updateClaimStatus(long id, String status, String reason) {
        jdbc.update("UPDATE claims SET status = ?, reason = ? WHERE id = ?", status, reason, id);
    }

    // ---- runs ----
    public void addRun(String tenant, String source, String file, String countsJson) {
        jdbc.update("INSERT INTO ingest_runs (tenant_id, source, file, counts) VALUES (?,?,?,?)",
                tenant, source, file, countsJson);
    }

    public JdbcTemplate jdbc() { return jdbc; }
}
