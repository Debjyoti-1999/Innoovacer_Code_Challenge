package com.example.caregap;

import java.util.*;

public final class Fixtures {
    private Fixtures() {}

    public static Map<String, Object> member(String id, Object... kv) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("member_id", id); m.put("first_name", "A"); m.put("last_name", "B"); m.put("sex", "F");
        m.put("birth_year", 1960); m.put("preferred_language", "en"); m.put("phone", "(504) 555-0100");
        m.put("care_manager", "Dube N."); m.put("risk_level", "Moderate"); m.put("open_gaps", List.of("EED"));
        m.put("last_contact_at", null); m.put("last_contact_outcome", null);
        m.put("contact_prefs", new LinkedHashMap<>(Map.of("phone", true, "sms", false, "do_not_contact", false)));
        m.put("deceased_date", null);
        for (int i = 0; i < kv.length; i += 2) m.put((String) kv[i], kv[i + 1]);
        return m;
    }

    public static Map<String, Object> page(String snap, Map<String, Object>... recs) {
        Map<String, Object> p = new LinkedHashMap<>();
        p.put("snapshot_date", snap); p.put("page", 1); p.put("total_pages", 1); p.put("data", List.of(recs));
        return p;
    }

    public static Map<String, Object> claims(Map<String, Object>... cs) {
        return Map.of("data", List.of(cs));
    }

    public static Map<String, Object> claim(String id, String code, String sd, String rd, String note) {
        return new LinkedHashMap<>(Map.of("member_id", id, "code", code, "service_date", sd, "received_date", rd, "note", note));
    }
}
