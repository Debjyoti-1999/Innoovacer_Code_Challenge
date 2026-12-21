package com.example.caregap.domain;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.text.Normalizer;
import java.util.*;
import java.util.regex.Pattern;

/** Pure functions: canonicalisation, keys, claim matching, merge, summary. No I/O, no framework. */
public final class Merge {
    private Merge() {}

    public static final Set<String> TRACKED_GAPS = Set.of("BCS-E", "EED", "COL-E");
    public static final Map<String, Integer> RISK_RANK = Map.of("Low", 1, "Moderate", 2, "High", 3, "Very High", 4);
    private static final Pattern PHONE = Pattern.compile("^\\(\\d{3}\\) \\d{3}-\\d{4}$");
    private static final Pattern WS = Pattern.compile("\\s+");
    private static final Pattern COMBINING = Pattern.compile("\\p{M}+");
    public static final String CONFLICT_FLAG = "conflicting_payload_same_timestamp";

    /** Case/diacritic/whitespace-insensitive form used for search. */
    public static String normText(String s) {
        if (s == null || s.isEmpty()) return "";
        String n = Normalizer.normalize(s, Normalizer.Form.NFKD);
        n = COMBINING.matcher(n).replaceAll("");
        return WS.matcher(n).replaceAll(" ").trim().toLowerCase(Locale.ROOT);
    }

    // ---------- canonicalisation / keys ----------

    /** Sorted keys, trimmed strings, open_gaps sorted + de-duplicated. */
    @SuppressWarnings("unchecked")
    public static Map<String, Object> canonicalMember(Map<String, Object> rec) {
        Map<String, Object> out = (Map<String, Object>) canon(rec);
        Object g = rec.get("open_gaps");
        TreeSet<String> gaps = new TreeSet<>();
        if (g instanceof List<?> l) for (Object o : l) if (o != null) gaps.add(o.toString().trim());
        out.put("open_gaps", new ArrayList<>(gaps));
        return out;
    }

    private static Object canon(Object o) {
        if (o instanceof Map<?, ?> m) {
            TreeMap<String, Object> t = new TreeMap<>();
            for (Map.Entry<?, ?> e : m.entrySet()) t.put(String.valueOf(e.getKey()), canon(e.getValue()));
            return t;
        }
        if (o instanceof List<?> l) {
            List<Object> r = new ArrayList<>();
            for (Object x : l) r.add(canon(x));
            return r;
        }
        if (o instanceof String s) return s.trim();
        return o;
    }

    /** Deterministic JSON: sorted keys, no whitespace, non-ASCII left as-is. */
    public static String canonicalJson(Object o) {
        StringBuilder sb = new StringBuilder();
        write(sb, canon(o));
        return sb.toString();
    }

    private static void write(StringBuilder sb, Object o) {
        if (o == null) sb.append("null");
        else if (o instanceof Map<?, ?> m) {
            sb.append('{');
            boolean first = true;
            for (Map.Entry<?, ?> e : new TreeMap<>(m).entrySet()) {
                if (!first) sb.append(',');
                first = false;
                str(sb, String.valueOf(e.getKey()));
                sb.append(':');
                write(sb, e.getValue());
            }
            sb.append('}');
        } else if (o instanceof List<?> l) {
            sb.append('[');
            for (int i = 0; i < l.size(); i++) {
                if (i > 0) sb.append(',');
                write(sb, l.get(i));
            }
            sb.append(']');
        } else if (o instanceof String s) str(sb, s);
        else sb.append(o); // Number, Boolean
    }

    private static void str(StringBuilder sb, String s) {
        sb.append('"');
        for (char c : s.toCharArray()) {
            switch (c) {
                case '"' -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                default -> { if (c < 0x20) sb.append(String.format("\\u%04x", (int) c)); else sb.append(c); }
            }
        }
        sb.append('"');
    }

    public static String sha256(String s) {
        try {
            byte[] d = MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            for (byte b : d) sb.append(String.format("%02x", b));
            return sb.toString();
        } catch (Exception e) { throw new IllegalStateException(e); }
    }

    public static String payloadHash(Object o) { return sha256(canonicalJson(o)); }

    /** source + member_id + SHA-256(canonical payload). */
    public static String dedupKey(String source, String memberId, String hash) {
        return source + ":" + memberId + ":" + hash;
    }

    public static boolean phoneValid(String p) {
        if (p == null || !PHONE.matcher(p).matches()) return false;
        return !p.replaceAll("[()\\- ]", "").startsWith("000");
    }

    public static String eventTsFromDate(String d) { return d + "T00:00:00Z"; }

    // ---------- merge ----------

    /** Latest event timestamp wins; ties keep the existing record. */
    public static MergeResult mergeMember(MemberData existing, MemberData incoming) {
        if (existing == null) return new MergeResult(incoming, "inserted");
        int cmp = incoming.eventTs.compareTo(existing.eventTs);
        if (cmp > 0) {
            MemberData merged = incoming.copy();
            merged.mergeFlags = new ArrayList<>(existing.mergeFlags);
            merged.mergeFlags.remove(CONFLICT_FLAG);
            if (existing.deceasedDate != null && incoming.deceasedDate == null) {
                merged.deceasedDate = existing.deceasedDate;
                merged.mergeFlags.add("deceased_date_dropped_by_newer_snapshot");
            }
            return new MergeResult(merged, "replaced");
        }
        if (cmp == 0 && !incoming.payloadHash.equals(existing.payloadHash)) {
            MemberData kept = existing.copy();
            if (!kept.mergeFlags.contains(CONFLICT_FLAG)) kept.mergeFlags.add(CONFLICT_FLAG);
            return new MergeResult(kept, "conflict");
        }
        return new MergeResult(existing, "stale");
    }

    // ---------- claim matching ----------

    /**
     * A gap closes only when ALL hold: member known; note == closes_gap; code is a tracked measure;
     * service in the measurement year and not after received; gap open in the snapshot; claim
     * received after the snapshot. Otherwise informational / redundant / review / orphan.
     */
    public static ClaimEval evaluateClaim(Claim c, MemberData m, int year) {
        if (m == null) return new ClaimEval("orphan", "member_not_found");
        if (!"closes_gap".equals(c.note())) return new ClaimEval("informational", "note_not_closes_gap");
        if (!TRACKED_GAPS.contains(c.code())) return new ClaimEval("informational", "code_not_a_tracked_gap_measure");
        String sd = c.serviceDate(), rd = c.receivedDate();
        if (sd == null || sd.isEmpty() || rd == null || rd.isEmpty()) return new ClaimEval("review", "missing_dates");
        if (!sd.startsWith(String.valueOf(year))) return new ClaimEval("review", "service_outside_measurement_period");
        if (sd.compareTo(rd) > 0) return new ClaimEval("review", "service_date_after_received_date");
        if (!m.sourceOpenGaps.contains(c.code())) return new ClaimEval("redundant", "gap_not_open_in_snapshot");
        if (m.snapshotDate != null && rd.compareTo(m.snapshotDate) <= 0)
            return new ClaimEval("review", "gap_open_in_snapshot_taken_after_claim_received");
        return new ClaimEval("applied", "service_code_member_period_status_match");
    }

    // ---------- summary ----------

    /** Recomputes the denormalised summary fields on m from its source gaps and evaluated claims. */
    public static void computeSummary(MemberData m, List<EvaluatedClaim> claims) {
        TreeSet<String> closed = new TreeSet<>();
        for (EvaluatedClaim c : claims) if ("applied".equals(c.status())) closed.add(c.code());
        List<String> effective = new ArrayList<>();
        for (String g : m.sourceOpenGaps) if (!closed.contains(g)) effective.add(g);

        List<String> reasons = new ArrayList<>();
        if (m.deceasedDate != null) reasons.add("deceased");
        if (m.doNotContact) reasons.add("do_not_contact");
        boolean suppressed = !reasons.isEmpty();
        boolean validPhone = phoneValid(m.phone);
        boolean channelOk = m.prefPhone || m.prefSms;
        boolean wrongNumber = "wrong_number".equals(m.lastContactOutcome);

        TreeSet<String> w = new TreeSet<>(m.mergeFlags);
        if (!validPhone) w.add("invalid_or_missing_phone");
        if (wrongNumber) w.add("last_outcome_wrong_number");
        if (m.doNotContact && channelOk) w.add("do_not_contact_conflicts_with_channel_flags");
        if (m.deceasedDate != null && !m.sourceOpenGaps.isEmpty()) w.add("deceased_member_has_open_gaps");
        if (m.sourceOpenGaps.contains("BCS-E") && "M".equals(m.sex)) w.add("bcs_e_gap_on_male_member_check_eligibility");
        if (!channelOk && !suppressed) w.add("no_permitted_contact_channel");
        String lastRcv = null;
        for (EvaluatedClaim c : claims) {
            if ("review".equals(c.status())) w.add("claim_needs_review:" + c.code() + ":" + c.reason());
            if (c.receivedDate() != null && (lastRcv == null || c.receivedDate().compareTo(lastRcv) > 0)) lastRcv = c.receivedDate();
        }
        m.effectiveGaps = effective;
        m.closedGaps = new ArrayList<>(closed);
        m.gapCount = effective.size();
        m.suppressed = suppressed;
        m.suppressionReasons = reasons;
        m.contactable = !suppressed && validPhone && channelOk && !wrongNumber;
        m.warnings = new ArrayList<>(w);
        m.lastClaimReceived = lastRcv;
    }
}
