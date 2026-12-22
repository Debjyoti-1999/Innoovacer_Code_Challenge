package com.example.caregap.web;

import com.example.caregap.service.IngestService;
import com.example.caregap.service.QueryService;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.util.HtmlUtils;

import java.util.*;
import java.util.regex.Pattern;

@RestController
public class ApiController {
    private static final Pattern TENANT = Pattern.compile("^[a-z0-9][a-z0-9\\-_]{1,62}$");

    private final QueryService queries;
    private final IngestService ingest;
    private final JdbcTemplate jdbc;
    private final String defaultTenant;

    public ApiController(QueryService queries, IngestService ingest, JdbcTemplate jdbc,
                         @Value("${caregap.default-tenant}") String defaultTenant) {
        this.queries = queries; this.ingest = ingest; this.jdbc = jdbc; this.defaultTenant = defaultTenant;
    }

    private String tenant(String header) {
        String t = (header == null || header.isBlank()) ? defaultTenant : header;
        if (!TENANT.matcher(t).matches()) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "invalid X-Tenant-ID");
        return t;
    }

    // ---- health ----
    @GetMapping("/healthz")
    public Map<String, String> healthz() { return Map.of("status", "ok"); }

    @GetMapping("/readyz")
    public org.springframework.http.ResponseEntity<Map<String, String>> readyz() {
        try {
            jdbc.queryForObject("SELECT 1", Integer.class);
            return org.springframework.http.ResponseEntity.ok(Map.of("status", "ready"));
        } catch (Exception e) {
            return org.springframework.http.ResponseEntity.status(503)
                    .body(Map.of("status", "not_ready", "error", e.getClass().getSimpleName()));
        }
    }

    // ---- reads ----
    @GetMapping("/v1/members/{memberId}")
    public Map<String, Object> member(@PathVariable String memberId,
                                      @RequestHeader(value = "X-Tenant-ID", required = false) String th) {
        Map<String, Object> v = queries.memberView(tenant(th), memberId);
        if (v == null) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "member not found for this tenant");
        return v;
    }

    @GetMapping("/v1/members")
    public Map<String, Object> search(@RequestParam("care_manager") String careManager,
                                      @RequestParam(defaultValue = "50") int limit,
                                      @RequestParam(defaultValue = "0") int offset,
                                      @RequestHeader(value = "X-Tenant-ID", required = false) String th) {
        if (careManager.isBlank()) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "care_manager required");
        return queries.searchByCareManager(tenant(th), careManager, Math.max(1, Math.min(limit, 200)), Math.max(0, offset));
    }

    @GetMapping("/v1/care-managers")
    public List<Map<String, Object>> careManagers(@RequestHeader(value = "X-Tenant-ID", required = false) String th) {
        return queries.careManagers(tenant(th));
    }

    @SuppressWarnings("unchecked")
    @GetMapping("/v1/care-managers/{name}/worklist")
    public Map<String, Object> worklist(@PathVariable String name,
                                        @RequestParam(value = "as_of", required = false) String asOf,
                                        @RequestParam(defaultValue = "50") int limit,
                                        @RequestHeader(value = "X-Tenant-ID", required = false) String th) {
        if (asOf != null && !asOf.matches("^\\d{4}-\\d{2}-\\d{2}$"))
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "as_of must be YYYY-MM-DD");
        String t = tenant(th);
        Map<String, Object> r = queries.resolveCareManager(t, name);
        if (!r.containsKey("norm"))
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "care manager not found or ambiguous; candidates: " + r.get("candidates"));
        return queries.worklist(t, r.get("norm").toString(), r.get("display").toString(), asOf, Math.max(1, Math.min(limit, 200)));
    }

    
    @PostMapping("/v1/ingest/members")
    public Map<String, Object> ingestMembers(@RequestBody Map<String, Object> body,
                                             @RequestHeader(value = "X-Tenant-ID", required = false) String th) {
        return ingest.ingestMembers(tenant(th), body, "api");
    }

    @PostMapping("/v1/ingest/claims")
    public Map<String, Object> ingestClaims(@RequestBody Map<String, Object> body,
                                            @RequestHeader(value = "X-Tenant-ID", required = false) String th) {
        return ingest.ingestClaims(tenant(th), body, "api");
    }

    
    @GetMapping("/admin/status")
    public Map<String, Object> adminStatus(@RequestHeader(value = "X-Tenant-ID", required = false) String th) {
        return queries.status(tenant(th));
    }

    @SuppressWarnings("unchecked")
    @GetMapping(value = "/admin", produces = MediaType.TEXT_HTML_VALUE)
    public String adminView(@RequestHeader(value = "X-Tenant-ID", required = false) String th) {
        String t = tenant(th);
        Map<String, Object> st = queries.status(t);
        StringBuilder sb = new StringBuilder("<!doctype html><meta charset=utf-8><title>Status</title>"
                + "<style>body{font:14px system-ui;margin:2rem;max-width:760px}td,th{padding:2px 12px;text-align:left}</style>"
                + "<h1>Ingest status</h1><p>Tenant: <b>" + HtmlUtils.htmlEscape(t) + "</b></p>");
        Object li = st.get("last_ingest");
        sb.append("<p>Last ingest: ").append(li == null ? "never" : HtmlUtils.htmlEscape(li.toString())).append("</p>");
        sb.append("<h3>Counts</h3>").append(table((Map<String, Object>) st.get("counts")));
        sb.append("<h3>Claims by status</h3>").append(table((Map<String, Object>) st.get("claims_by_status")));
        Map<String, Object> cms = new LinkedHashMap<>();
        for (Map<String, Object> c : (List<Map<String, Object>>) st.get("care_managers")) cms.put(String.valueOf(c.get("name")), c.get("members"));
        sb.append("<h3>Members per care manager</h3>").append(table(cms));
        return sb.toString();
    }

    private static String table(Map<String, Object> m) {
        StringBuilder sb = new StringBuilder("<table>");
        m.forEach((k, v) -> sb.append("<tr><td>").append(HtmlUtils.htmlEscape(k)).append("</td><td>")
                .append(HtmlUtils.htmlEscape(String.valueOf(v))).append("</td></tr>"));
        return sb.append("</table>").toString();
    }

    @ExceptionHandler(IllegalArgumentException.class)
    @ResponseStatus(HttpStatus.UNPROCESSABLE_ENTITY)
    public Map<String, String> badInput(IllegalArgumentException e) { return Map.of("error", e.getMessage()); }

    @ExceptionHandler(org.springframework.dao.DuplicateKeyException.class)
    @ResponseStatus(HttpStatus.CONFLICT)
    public Map<String, String> raced(Exception e) {
        return Map.of("error", "concurrent ingest of the same payload; the unique key rejected it. Safe to retry.");
    }
}
