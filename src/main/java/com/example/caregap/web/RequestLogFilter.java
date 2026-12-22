package com.example.caregap.web;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

/** One structured JSON log line per request. */
@Component
public class RequestLogFilter extends OncePerRequestFilter {
    private static final Logger log = LoggerFactory.getLogger("api");
    private final ObjectMapper mapper;

    public RequestLogFilter(ObjectMapper mapper) { this.mapper = mapper; }

    @Override
    protected void doFilterInternal(HttpServletRequest req, HttpServletResponse res, FilterChain chain)
            throws ServletException, IOException {
        String rid = req.getHeader("x-request-id") != null ? req.getHeader("x-request-id") : UUID.randomUUID().toString().substring(0, 12);
        res.setHeader("x-request-id", rid);
        long t0 = System.nanoTime();
        try {
            chain.doFilter(req, res);
        } finally {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("ts", Instant.now().toString()); m.put("level", "INFO"); m.put("msg", "request");
            m.put("request_id", rid); m.put("method", req.getMethod()); m.put("path", req.getRequestURI());
            m.put("status", res.getStatus()); m.put("ms", Math.round((System.nanoTime() - t0) / 1e5) / 10.0);
            m.put("tenant", req.getHeader("X-Tenant-ID"));
            try { log.info(mapper.writeValueAsString(m)); } catch (Exception ignored) { }
        }
    }
}
