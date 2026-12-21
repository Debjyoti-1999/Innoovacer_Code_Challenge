package com.example.caregap.domain;

import org.junit.jupiter.api.Test;

import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

class MergeTest {
    private static MemberData md(String ts, String hash) {
        MemberData m = new MemberData();
        m.memberId = "S1"; m.eventTs = ts; m.payloadHash = hash; m.snapshotDate = ts.substring(0, 10);
        m.sourceOpenGaps = new ArrayList<>(List.of("EED", "COL-E")); m.phone = "(504) 555-0100"; m.prefPhone = true;
        return m;
    }
    private static Claim claim(String code, String sd, String rd, String note) { return new Claim("S1", code, sd, rd, note); }

    @Test void hashIgnoresKeyAndGapOrderAndWhitespace() {
        Map<String, Object> a = new LinkedHashMap<>(); a.put("member_id", "S1"); a.put("open_gaps", List.of("EED", "COL-E")); a.put("z", " v ");
        Map<String, Object> b = new LinkedHashMap<>(); b.put("z", "v"); b.put("open_gaps", List.of("COL-E", "EED")); b.put("member_id", "S1");
        assertEquals(Merge.payloadHash(Merge.canonicalMember(a)), Merge.payloadHash(Merge.canonicalMember(b)));
        assertEquals("members_api:S1:abc", Merge.dedupKey("members_api", "S1", "abc"));
    }

    @Test void searchTextIgnoresDiacriticsAndCase() { assertEquals("engstrom k.", Merge.normText("Engström  K.")); }

    @Test void newerSnapshotWinsOlderIgnored() {
        MemberData ex = md("2026-12-11T00:00:00Z", "h1");
        assertEquals("replaced", Merge.mergeMember(ex, md("2026-12-12T00:00:00Z", "h2")).outcome());
        assertEquals("stale", Merge.mergeMember(ex, md("2026-12-01T00:00:00Z", "h3")).outcome());
        assertEquals("inserted", Merge.mergeMember(null, ex).outcome());
    }

    @Test void sameTimestampDifferentPayloadKeepsExistingAndFlags() {
        MergeResult r = Merge.mergeMember(md("2026-12-11T00:00:00Z", "h1"), md("2026-12-11T00:00:00Z", "h4"));
        assertEquals("conflict", r.outcome());
        assertEquals("h1", r.member().payloadHash);
        assertTrue(r.member().mergeFlags.contains(Merge.CONFLICT_FLAG));
    }

    @Test void deceasedDateIsStickyAndFlagged() {
        MemberData ex = md("2026-12-11T00:00:00Z", "h1"); ex.deceasedDate = "2026-11-07";
        MergeResult r = Merge.mergeMember(ex, md("2026-12-12T00:00:00Z", "h2"));
        assertEquals("2026-11-07", r.member().deceasedDate);
        assertTrue(r.member().mergeFlags.contains("deceased_date_dropped_by_newer_snapshot"));
    }

    @Test void claimRules() {
        MemberData m = md("2026-12-11T00:00:00Z", "h1");
        assertEquals("applied", Merge.evaluateClaim(claim("EED", "2026-12-13", "2026-12-16", "closes_gap"), m, 2026).status());
        assertEquals("orphan", Merge.evaluateClaim(claim("EED", "2026-12-13", "2026-12-16", "closes_gap"), null, 2026).status());
        assertEquals("informational", Merge.evaluateClaim(claim("EED", "2026-12-13", "2026-12-16", "informational"), m, 2026).status());
        assertEquals("informational", Merge.evaluateClaim(claim("FLU", "2026-12-13", "2026-12-16", "closes_gap"), m, 2026).status());
        assertEquals("review", Merge.evaluateClaim(claim("EED", "2025-12-13", "2026-12-16", "closes_gap"), m, 2026).status());
        assertEquals("review", Merge.evaluateClaim(claim("EED", "2026-12-20", "2026-12-16", "closes_gap"), m, 2026).status());
        assertEquals("redundant", Merge.evaluateClaim(claim("BCS-E", "2026-12-13", "2026-12-16", "closes_gap"), m, 2026).status());
        assertEquals("review", Merge.evaluateClaim(claim("EED", "2026-12-09", "2026-12-10", "closes_gap"), m, 2026).status());
    }

    @Test void summaryClosesGapAndAppliesSuppression() {
        MemberData m = md("2026-12-11T00:00:00Z", "h1");
        List<EvaluatedClaim> ev = List.of(new EvaluatedClaim("EED", "applied", "ok", "2026-12-16"));
        Merge.computeSummary(m, ev);
        assertEquals(List.of("COL-E"), m.effectiveGaps);
        assertEquals(List.of("EED"), m.closedGaps);
        assertTrue(m.contactable);
        m.doNotContact = true; Merge.computeSummary(m, ev);
        assertTrue(m.suppressed); assertFalse(m.contactable);
        assertTrue(m.warnings.contains("do_not_contact_conflicts_with_channel_flags"));
        m.doNotContact = false; m.phone = "N/A"; Merge.computeSummary(m, ev);
        assertFalse(m.contactable); assertTrue(m.warnings.contains("invalid_or_missing_phone"));
    }
}
