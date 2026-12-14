package com.liarcas.rootcause.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import java.time.Duration;
import java.time.Instant;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.elasticsearch.core.ElasticsearchOperations;
import org.springframework.data.elasticsearch.core.mapping.IndexCoordinates;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.elasticsearch.ElasticsearchContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import com.liarcas.rootcause.document.LogEventDocument;
import com.liarcas.rootcause.dto.LogEntryResponse;
import com.liarcas.rootcause.dto.LogQueryFilter;
import com.liarcas.rootcause.dto.PagedResponse;
import com.liarcas.rootcause.index.IndexNameUtil;

/**
 * Integration test proving that tenant-scoped log queries never leak data across tenants.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.MOCK)
@Testcontainers
class LogQueryServiceIT {

    @Container
    static ElasticsearchContainer elasticsearch =
            new ElasticsearchContainer("docker.elastic.co/elasticsearch/elasticsearch:8.12.0")
                    .withEnv("discovery.type", "single-node")
                    .withEnv("xpack.security.enabled", "false")
                    .withEnv("ES_JAVA_OPTS", "-Xms512m -Xmx512m");

    @Autowired
    private LogQueryService logQueryService;

    @Autowired
    private ElasticsearchOperations elasticsearchOperations;

    @Autowired
    private IndexNameUtil indexNameUtil;

    @DynamicPropertySource
    static void registerProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.elasticsearch.uris", () -> "http://" + elasticsearch.getHttpHostAddress());
    }

    private static final LogQueryFilter NO_FILTER = new LogQueryFilter(null, null, null, null);

    @Test
    void shouldNotReturnOtherTenantsLogsEvenWhenQueriedDirectly() {
        seed("tenant-001", "log-t1-1", "checkout-service", "ERROR", "tenant-001 failure");
        seed("tenant-002", "log-t2-1", "checkout-service", "ERROR", "tenant-002 failure");

        await().atMost(Duration.ofSeconds(10)).untilAsserted(() -> {
            PagedResponse<LogEntryResponse> tenant001Results =
                    logQueryService.queryLogs("tenant-001", NO_FILTER, 0, 20);

            assertThat(tenant001Results.content())
                    .extracting(LogEntryResponse::id)
                    .containsExactly("log-t1-1");

            PagedResponse<LogEntryResponse> tenant002Results =
                    logQueryService.queryLogs("tenant-002", NO_FILTER, 0, 20);

            assertThat(tenant002Results.content())
                    .extracting(LogEntryResponse::id)
                    .containsExactly("log-t2-1");
        });
    }

    @Test
    void shouldNotLeakOtherTenantDataViaServiceNameFilter() {
        seed("tenant-003", "log-t3-1", "shared-service-name", "INFO", "tenant-003 event");
        seed("tenant-004", "log-t4-1", "shared-service-name", "INFO", "tenant-004 event");

        await().atMost(Duration.ofSeconds(10)).untilAsserted(() -> {
            LogQueryFilter filter = new LogQueryFilter("shared-service-name", null, null, null);

            PagedResponse<LogEntryResponse> tenant003Results =
                    logQueryService.queryLogs("tenant-003", filter, 0, 20);

            assertThat(tenant003Results.content())
                    .hasSize(1)
                    .extracting(LogEntryResponse::id)
                    .containsExactly("log-t3-1");
        });
    }

    @Test
    void shouldNotLeakAcrossTenantsWhoseIdsSanitizeToTheSameIndex() {
        // Both tenant ids resolve to liarcas-logs-tenant-x after index-name sanitization.
        seed("tenant-x", "log-lower-1", "checkout-service", "ERROR", "lower-case tenant event");
        seed("TENANT-X", "log-upper-1", "checkout-service", "ERROR", "upper-case tenant event");
        assertThat(indexNameUtil.getTenantIndexName("tenant-x"))
                .isEqualTo(indexNameUtil.getTenantIndexName("TENANT-X"));

        LogQueryFilter filter = new LogQueryFilter("checkout-service", null, null, null);

        assertThat(logQueryService.queryLogs("tenant-x", filter, 0, 20).content())
                .extracting(LogEntryResponse::id)
                .containsExactly("log-lower-1");
        assertThat(logQueryService.queryLogs("TENANT-X", filter, 0, 20).content())
                .extracting(LogEntryResponse::id)
                .containsExactly("log-upper-1");
    }

    @Test
    void shouldApplyLevelAndTimeRangeFiltersAndPaginateNewestFirst() {
        Instant base = Instant.parse("2026-03-01T10:00:00Z");
        seed("tenant-005", "log-old", "api", "ERROR", "too old", base.minusSeconds(3600));
        seed("tenant-005", "log-1", "api", "ERROR", "first", base);
        seed("tenant-005", "log-2", "api", "ERROR", "second", base.plusSeconds(60));
        seed("tenant-005", "log-3", "api", "ERROR", "third", base.plusSeconds(120));
        seed("tenant-005", "log-info", "api", "INFO", "wrong level", base.plusSeconds(30));

        LogQueryFilter filter = new LogQueryFilter("api", "error", base, base.plusSeconds(120));

        PagedResponse<LogEntryResponse> firstPage = logQueryService.queryLogs("tenant-005", filter, 0, 2);
        assertThat(firstPage.content()).extracting(LogEntryResponse::id).containsExactly("log-3", "log-2");
        assertThat(firstPage.totalElements()).isEqualTo(3);
        assertThat(firstPage.totalPages()).isEqualTo(2);

        PagedResponse<LogEntryResponse> secondPage = logQueryService.queryLogs("tenant-005", filter, 1, 2);
        assertThat(secondPage.content()).extracting(LogEntryResponse::id).containsExactly("log-1");
        assertThat(secondPage.content().get(0).timestamp()).isEqualTo(base);
    }

    @Test
    void shouldReturnEmptyPageWhenTenantIndexDoesNotExist() {
        PagedResponse<LogEntryResponse> results =
                logQueryService.queryLogs("tenant-with-no-logs", NO_FILTER, 0, 20);

        assertThat(results.content()).isEmpty();
        assertThat(results.totalElements()).isZero();
    }

    private void seed(String tenantId, String id, String serviceName, String level, String message) {
        seed(tenantId, id, serviceName, level, message, Instant.now());
    }

    private void seed(String tenantId, String id, String serviceName, String level, String message, Instant timestamp) {
        LogEventDocument document = new LogEventDocument();
        document.setId(id);
        document.setTenantId(tenantId);
        document.setServiceName(serviceName);
        document.setLevel(level);
        document.setMessage(message);
        document.setTimestamp(timestamp);

        IndexCoordinates indexCoordinates = IndexCoordinates.of(indexNameUtil.getTenantIndexName(tenantId));
        // Mirror log-processing-service's write path: create the tenant index with the
        // document's explicit mapping (timestamp as date/epoch_millis) before indexing,
        // instead of relying on Elasticsearch's dynamic mapping inference.
        var indexOps = elasticsearchOperations.indexOps(indexCoordinates);
        if (!indexOps.exists()) {
            var documentIndexOps = elasticsearchOperations.indexOps(LogEventDocument.class);
            indexOps.create(documentIndexOps.createSettings());
            indexOps.putMapping(documentIndexOps.createMapping());
        }
        elasticsearchOperations.save(document, indexCoordinates);
        indexOps.refresh();
    }
}
