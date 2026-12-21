package com.example.caregap.web;

import com.example.caregap.service.IngestService;
import com.example.caregap.service.QueryService;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.stereotype.Component;

/** SEED_ON_START=true loads ./data once if the tenant has no members yet. Replay-safe anyway. */
@Component
public class Seeder implements ApplicationRunner {
    private final IngestService ingest;
    private final QueryService queries;
    private final boolean seed;
    private final String tenant, dir;

    public Seeder(IngestService ingest, QueryService queries, @Value("${caregap.seed-on-start}") boolean seed,
                  @Value("${caregap.default-tenant}") String tenant, @Value("${caregap.data-dir}") String dir) {
        this.ingest = ingest; this.queries = queries; this.seed = seed; this.tenant = tenant; this.dir = dir;
    }

    @Override
    public void run(ApplicationArguments args) throws Exception {
        if (seed && ((Number) ((java.util.Map<?, ?>) queries.status(tenant).get("counts")).get("members")).longValue() == 0)
            ingest.ingestDirectory(tenant, dir);
    }
}
