package com.liarcas.rootcause.service;

import java.util.List;
import java.util.Locale;

import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.data.elasticsearch.core.ElasticsearchOperations;
import org.springframework.data.elasticsearch.core.SearchHit;
import org.springframework.data.elasticsearch.core.SearchHits;
import org.springframework.data.elasticsearch.core.mapping.IndexCoordinates;
import org.springframework.data.elasticsearch.core.query.Criteria;
import org.springframework.data.elasticsearch.core.query.CriteriaQuery;
import org.springframework.stereotype.Service;

import com.liarcas.rootcause.document.LogEventDocument;
import com.liarcas.rootcause.dto.LogEntryResponse;
import com.liarcas.rootcause.dto.LogQueryFilter;
import com.liarcas.rootcause.dto.PagedResponse;
import com.liarcas.rootcause.exception.InvalidLogQueryException;
import com.liarcas.rootcause.index.IndexNameUtil;

/**
 * Queries tenant-scoped Elasticsearch indices for log entries.
 *
 * Tenant isolation is enforced twice: the index is always resolved from the caller's
 * authenticated tenantId, and every query carries an exact tenantId term filter. No
 * request input can select a different tenant's index or documents.
 */
@Service
public class LogQueryService {

    /** Log levels accepted by the ingestion pipeline; used to validate the level filter. */
    public static final List<String> VALID_LEVELS = List.of("TRACE", "DEBUG", "INFO", "WARN", "ERROR", "FATAL");

    private static final int MAX_PAGE_SIZE = 200;
    /** Matches Elasticsearch's default index.max_result_window for from + size paging. */
    private static final int MAX_RESULT_WINDOW = 10_000;
    private static final String TIMESTAMP_FIELD = "timestamp";

    private final ElasticsearchOperations elasticsearchOperations;
    private final IndexNameUtil indexNameUtil;

    public LogQueryService(ElasticsearchOperations elasticsearchOperations, IndexNameUtil indexNameUtil) {
        this.elasticsearchOperations = elasticsearchOperations;
        this.indexNameUtil = indexNameUtil;
    }

    /**
     * Queries logs belonging to a single tenant, applying the given filters and pagination.
     *
     * @param tenantId tenant identifier resolved from the authenticated caller
     * @param filter optional filters to narrow the result set
     * @param page zero-based page index
     * @param size page size, capped at {@value #MAX_PAGE_SIZE}
     * @return a page of matching log entries scoped to the tenant
     */
    public PagedResponse<LogEntryResponse> queryLogs(String tenantId, LogQueryFilter filter, int page, int size) {
        if (tenantId == null || tenantId.isBlank()) {
            throw new IllegalArgumentException("tenantId is required");
        }
        validate(filter, page, size);

        String tenantIndexName = indexNameUtil.getTenantIndexName(tenantId);
        IndexCoordinates indexCoordinates = IndexCoordinates.of(tenantIndexName);

        if (!elasticsearchOperations.indexOps(indexCoordinates).exists()) {
            return new PagedResponse<>(List.of(), page, size, 0, 0);
        }

        Criteria criteria = buildCriteria(tenantId, filter);
        CriteriaQuery query = new CriteriaQuery(criteria);
        query.setPageable(PageRequest.of(page, size, Sort.by(Sort.Direction.DESC, TIMESTAMP_FIELD)));
        query.setTrackTotalHits(true);

        SearchHits<LogEventDocument> searchHits =
                elasticsearchOperations.search(query, LogEventDocument.class, indexCoordinates);

        List<LogEntryResponse> content = searchHits.getSearchHits().stream()
                .map(SearchHit::getContent)
                .map(this::toResponse)
                .toList();

        long totalElements = searchHits.getTotalHits();
        int totalPages = (int) Math.ceil((double) totalElements / size);

        return new PagedResponse<>(content, page, size, totalElements, totalPages);
    }

    private void validate(LogQueryFilter filter, int page, int size) {
        if (page < 0) {
            throw new InvalidLogQueryException("page must be zero or greater");
        }
        if (size < 1 || size > MAX_PAGE_SIZE) {
            throw new InvalidLogQueryException("size must be between 1 and " + MAX_PAGE_SIZE);
        }
        if ((long) (page + 1) * size > MAX_RESULT_WINDOW) {
            throw new InvalidLogQueryException(
                    "page and size exceed the maximum result window of " + MAX_RESULT_WINDOW
                            + "; narrow the time range instead of paging deeper");
        }
        if (filter.level() != null && !filter.level().isBlank()
                && !VALID_LEVELS.contains(filter.level().toUpperCase(Locale.ROOT))) {
            throw new InvalidLogQueryException("level must be one of " + VALID_LEVELS);
        }
        if (filter.from() != null && filter.to() != null && filter.from().isAfter(filter.to())) {
            throw new InvalidLogQueryException("from must not be after to");
        }
    }

    private Criteria buildCriteria(String tenantId, LogQueryFilter filter) {
        // Index sanitization is lossy (e.g. "tenant-a" and "TENANT-A" share an index), so the
        // exact tenantId term is always enforced in addition to index-level scoping.
        Criteria criteria = Criteria.where("tenantId").is(tenantId);

        if (filter.serviceName() != null && !filter.serviceName().isBlank()) {
            criteria = criteria.and(Criteria.where("serviceName").is(filter.serviceName()));
        }
        if (filter.level() != null && !filter.level().isBlank()) {
            criteria = criteria.and(Criteria.where("level").is(filter.level().toUpperCase(Locale.ROOT)));
        }
        if (filter.from() != null) {
            criteria = criteria.and(Criteria.where(TIMESTAMP_FIELD).greaterThanEqual(filter.from()));
        }
        if (filter.to() != null) {
            criteria = criteria.and(Criteria.where(TIMESTAMP_FIELD).lessThanEqual(filter.to()));
        }

        return criteria;
    }

    private LogEntryResponse toResponse(LogEventDocument document) {
        return new LogEntryResponse(
                document.getId(),
                document.getServiceName(),
                document.getComponent(),
                document.getEnvironment(),
                document.getServiceVersion(),
                document.getInstanceId(),
                document.getTraceId(),
                document.getLevel(),
                document.getMessage(),
                document.getExceptionType(),
                document.getStackTraceHash(),
                document.getTimestamp()
        );
    }
}
