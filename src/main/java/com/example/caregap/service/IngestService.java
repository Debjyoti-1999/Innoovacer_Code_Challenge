package com.example.caregap.service;

import com.example.caregap.domain.*;
import com.example.caregap.store.Repo;
import com.example.caregap.store.Repo.ClaimRow;
import com.example.caregap.store.Repo.RawRow;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.io.File;
import java.util.*;

@Service
public class IngestService {
    private static final Logger log = LoggerFactory.getLogger("ingest");
    private static final List<String> REQUIRED_MEMBER = List.of("member_id", "risk_level", "open_gaps",
            "last_contact_at", "contact_prefs", "deceased_date"); // documented in /v1/metadata
    private static final List<String> REQUIRED_CLAIM = List.of("member_id", "code", "service_date", "received_date", "note");

    private final Repo repo;
    private final ObjectMapper mapper;
    private final int year;

    public IngestService(Repo repo, ObjectMapper mapper, @Value("${caregap.measurement-year}") int year) {
        this.repo = repo; this.mapper = mapper; this.year = year;
    }

    private record Prepared(Map<String, Object> canon, String hash, String key) {}

    // ------------------------------------------------------------------ members
    @Transactional
    @SuppressWarnings("unchecked")
    public Map<String, Object> ingestMembers(String tenant, Map<String, Object> body, String label) {
        Object snapObj = body.get("snapshot_date");
        if (snapObj == null) throw new IllegalArgumentException("snapshot_date missing: cannot derive event timestamp");
        String snap = snapObj.toString();
        String ts = Merge.eventTsFromDate(snap);
        Map<String, Object> counts = newCounts();
        counts.put("page", body.get("page")); counts.put("total_pages", body.get("total_pages"));
        counts.putAll(Map.of("inserted", 0, "replaced", 0, "stale", 0, "conflict", 0));
        List<Map<String, String>> rejects = new ArrayList<>();

        LinkedHashMap<String, Prepared> prepared = new LinkedHashMap<>();
        int valid = 0;
        for (Map<String, Object> rec : (List<Map<String, Object>>) body.getOrDefault("data", List.of())) {
            inc(counts, "received");
            String err = validate(rec, REQUIRED_MEMBER);
            if (err == null && !(rec.get("open_gaps") instanceof List)) err = "open_gaps_not_list";
            if (err == null && !(rec.get("contact_prefs") instanceof Map)) err = "contact_prefs_not_object";
            if (err != null) { inc(counts, "rejected"); rejects.add(Map.of("member_id", String.valueOf(rec.get("member_id")), "error", err)); continue; }
            Map<String, Object> canon = Merge.canonicalMember(rec);
            String h = Merge.payloadHash(canon);
            String key = Merge.dedupKey("members_api", canon.get("member_id").toString(), h);
            valid++;
            prepared.putIfAbsent(key, new Prepared(canon, h, key));
        }
        Set<String> existing = repo.existingKeys(tenant, prepared.keySet());
        List<Prepared> fresh = prepared.values().stream().filter(p -> !existing.contains(p.key())).toList();
        counts.put("new_payloads", fresh.size());
        counts.put("duplicates", valid - fresh.size());
        List<RawRow> raw = new ArrayList<>();
        for (Prepared p : fresh) raw.add(new RawRow(p.canon().get("member_id").toString(), p.hash(), p.key(), ts, Merge.canonicalJson(p.canon())));
        if (!raw.isEmpty()) repo.insertRaw(tenant, "members_api", raw);

        LinkedHashSet<String> touched = new LinkedHashSet<>();
        for (Prepared p : fresh) {
            MemberData incoming = toMember(p.canon(), snap, ts, p.hash());
            MemberData current = repo.findMember(tenant, incoming.memberId);
            MergeResult r = Merge.mergeMember(current, incoming);
            inc(counts, r.outcome());
            if (!"stale".equals(r.outcome())) { repo.saveMember(tenant, r.member()); }
            touched.add(incoming.memberId);
        }
        for (String id : touched) recompute(tenant, id);
        counts.put("reject_count", counts.get("rejected"));
        record(tenant, "members_api", label, counts);
        counts.put("rejects", rejects);
        return counts;
    }

    @SuppressWarnings("unchecked")
    private MemberData toMember(Map<String, Object> c, String snap, String ts, String hash) {
        MemberData m = new MemberData();
        m.memberId = s(c, "member_id"); m.firstName = s(c, "first_name"); m.lastName = s(c, "last_name");
        m.sex = s(c, "sex"); m.preferredLanguage = s(c, "preferred_language"); m.phone = s(c, "phone");
        m.careManager = s(c, "care_manager"); m.careManagerNorm = Merge.normText(m.careManager);
        m.riskLevel = s(c, "risk_level"); m.riskRank = Merge.RISK_RANK.getOrDefault(m.riskLevel, 0);
        m.birthYear = c.get("birth_year") instanceof Number n ? n.intValue() : null;
        m.sourceOpenGaps = new ArrayList<>((List<String>) c.get("open_gaps"));
        m.lastContactAt = s(c, "last_contact_at"); m.lastContactOutcome = s(c, "last_contact_outcome");
        Map<String, Object> prefs = (Map<String, Object>) c.get("contact_prefs");
        m.prefPhone = Boolean.TRUE.equals(prefs.get("phone")); m.prefSms = Boolean.TRUE.equals(prefs.get("sms"));
        m.doNotContact = Boolean.TRUE.equals(prefs.get("do_not_contact"));
        m.deceasedDate = s(c, "deceased_date");
        m.snapshotDate = snap; m.eventTs = ts; m.payloadHash = hash;
        return m;
    }

    private static String s(Map<String, Object> m, String k) {
        Object o = m.get(k);
        return (o == null || o.toString().isEmpty()) ? null : o.toString();
    }

    // ------------------------------------------------------------------ claims
    @Transactional
    @SuppressWarnings("unchecked")
    public Map<String, Object> ingestClaims(String tenant, Map<String, Object> body, String label) {
        Map<String, Object> counts = newCounts();
        List<Map<String, String>> rejects = new ArrayList<>();
        LinkedHashMap<String, Map<String, Object>> prepared = new LinkedHashMap<>();
        LinkedHashMap<String, String> hashes = new LinkedHashMap<>();
        int valid = 0;
        for (Map<String, Object> rec : (List<Map<String, Object>>) body.getOrDefault("data", List.of())) {
            inc(counts, "received");
            String err = validate(rec, REQUIRED_CLAIM);
            if (err != null) { inc(counts, "rejected"); rejects.add(Map.of("member_id", String.valueOf(rec.get("member_id")), "error", err)); continue; }
            Map<String, Object> canon = (Map<String, Object>) mapper.convertValue(rec, Map.class);
            String h = Merge.payloadHash(canon);
            String key = Merge.dedupKey("claims_feed", rec.get("member_id").toString(), h);
            valid++;
            if (prepared.putIfAbsent(key, canon) == null) hashes.put(key, h);
        }
        Set<String> existing = repo.existingKeys(tenant, prepared.keySet());
        List<String> freshKeys = prepared.keySet().stream().filter(k -> !existing.contains(k)).toList();
        counts.put("new_payloads", freshKeys.size());
        counts.put("duplicates", valid - freshKeys.size());
        List<RawRow> raw = new ArrayList<>();
        LinkedHashSet<String> touched = new LinkedHashSet<>();
        for (String k : freshKeys) {
            Map<String, Object> r = prepared.get(k);
            raw.add(new RawRow(r.get("member_id").toString(), hashes.get(k), k, r.get("received_date").toString(), Merge.canonicalJson(r)));
        }
        if (!raw.isEmpty()) repo.insertRaw(tenant, "claims_feed", raw);
        for (String k : freshKeys) {
            Map<String, Object> r = prepared.get(k);
            repo.insertClaim(tenant, new Claim(r.get("member_id").toString(), r.get("code").toString(),
                    str(r.get("service_date")), str(r.get("received_date")), str(r.get("note"))), k);
            touched.add(r.get("member_id").toString());
        }
        for (String id : touched) recompute(tenant, id);
        record(tenant, "claims_feed", label, counts);
        counts.put("rejects", rejects);
        return counts;
    }

    private static String str(Object o) { return o == null ? null : o.toString(); }

    // ------------------------------------------------------------------ recompute
    /** Re-evaluates every claim for the member and rewrites the denormalised summary. Order-independent. */
    public void recompute(String tenant, String memberId) {
        MemberData m = repo.findMember(tenant, memberId);
        List<ClaimRow> claims = repo.claimsFor(tenant, memberId);
        if (m == null) {
            for (ClaimRow c : claims) repo.updateClaimStatus(c.id(), "orphan", "member_not_found");
            return;
        }
        List<EvaluatedClaim> ev = new ArrayList<>();
        for (ClaimRow c : claims) {
            ClaimEval e = Merge.evaluateClaim(c.claim(), m, year);
            if (!e.status().equals(c.status()) || !Objects.equals(e.reason(), c.reason()))
                repo.updateClaimStatus(c.id(), e.status(), e.reason());
            ev.add(new EvaluatedClaim(c.claim().code(), e.status(), e.reason(), c.claim().receivedDate()));
        }
        Merge.computeSummary(m, ev);
        repo.saveMember(tenant, m);
    }

    // ------------------------------------------------------------------ files
    @SuppressWarnings("unchecked")
    public List<Map<String, Object>> ingestDirectory(String tenant, String dir) throws Exception {
        List<Map<String, Object>> out = new ArrayList<>();
        File[] pages = new File(dir).listFiles((d, n) -> n.startsWith("members_page_") && n.endsWith(".json"));
        if (pages != null) {
            Arrays.sort(pages);
            for (File f : pages) {
                Map<String, Object> r = ingestMembers(tenant, mapper.readValue(f, Map.class), f.getName());
                r.put("file", f.getName());
                out.add(r);
            }
        }
        File claims = new File(dir, "recent_claims.json");
        if (claims.exists()) {
            Map<String, Object> r = ingestClaims(tenant, mapper.readValue(claims, Map.class), claims.getName());
            r.put("file", claims.getName());
            out.add(r);
        }
        return out;
    }

    // ------------------------------------------------------------------ helpers
    private static String validate(Map<String, Object> rec, List<String> required) {
        List<String> missing = required.stream().filter(f -> !rec.containsKey(f)).toList();
        if (!missing.isEmpty()) return "missing_fields:" + String.join(",", missing);
        Object id = rec.get("member_id");
        if (!(id instanceof String s) || s.isEmpty()) return "bad_member_id";
        return null;
    }

    private static Map<String, Object> newCounts() {
        Map<String, Object> c = new LinkedHashMap<>();
        for (String k : List.of("received", "new_payloads", "duplicates", "rejected")) c.put(k, 0);
        return c;
    }

    private static void inc(Map<String, Object> c, String k) { c.merge(k, 1, (a, b) -> (Integer) a + (Integer) b); }

    private void record(String tenant, String source, String label, Map<String, Object> counts) {
        try {
            repo.addRun(tenant, source, label, mapper.writeValueAsString(counts));
        } catch (Exception e) { throw new IllegalStateException(e); }
        Map<String, Object> line = new LinkedHashMap<>();
        line.put("msg", source.equals("members_api") ? "members_ingested" : "claims_ingested");
        line.put("tenant", tenant); line.put("file", label); line.putAll(counts);
        try { log.info(mapper.writeValueAsString(line)); } catch (Exception ignored) { }
    }
}
