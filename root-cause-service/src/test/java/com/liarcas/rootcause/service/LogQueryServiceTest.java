package com.liarcas.rootcause.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.elasticsearch.core.ElasticsearchOperations;
import org.springframework.data.elasticsearch.core.IndexOperations;
import org.springframework.data.elasticsearch.core.SearchHits;
import org.springframework.data.elasticsearch.core.mapping.IndexCoordinates;
import org.springframework.data.elasticsearch.core.query.Criteria;
import org.springframework.data.elasticsearch.core.query.CriteriaQuery;

import com.liarcas.rootcause.document.LogEventDocument;
import com.liarcas.rootcause.dto.LogQueryFilter;
import com.liarcas.rootcause.exception.InvalidLogQueryException;
import com.liarcas.rootcause.index.IndexNameUtil;

@ExtendWith(MockitoExtension.class)
class LogQueryServiceTest {

    private static final LogQueryFilter NO_FILTER = new LogQueryFilter(null, null, null, null);

    @Mock
    private ElasticsearchOperations elasticsearchOperations;

    @Mock
    private IndexOperations indexOperations;

    @Mock
    private IndexNameUtil indexNameUtil;

    @Mock
    private SearchHits<LogEventDocument> searchHits;

    @InjectMocks
    private LogQueryService logQueryService;

    @Test
    void shouldAlwaysFilterOnExactAuthenticatedTenantIdAndNormalizeLevel() {
        when(indexNameUtil.getTenantIndexName("Tenant-A")).thenReturn("liarcas-logs-tenant-a");
        when(elasticsearchOperations.indexOps(any(IndexCoordinates.class))).thenReturn(indexOperations);
        when(indexOperations.exists()).thenReturn(true);
        when(elasticsearchOperations.search(any(CriteriaQuery.class), eq(LogEventDocument.class), any(IndexCoordinates.class)))
                .thenReturn(searchHits);
        when(searchHits.getSearchHits()).thenReturn(List.of());
        when(searchHits.getTotalHits()).thenReturn(0L);

        logQueryService.queryLogs("Tenant-A", new LogQueryFilter("checkout-service", "error", null, null), 0, 20);

        ArgumentCaptor<CriteriaQuery> queryCaptor = ArgumentCaptor.forClass(CriteriaQuery.class);
        ArgumentCaptor<IndexCoordinates> indexCaptor = ArgumentCaptor.forClass(IndexCoordinates.class);
        verify(elasticsearchOperations).search(queryCaptor.capture(), eq(LogEventDocument.class), indexCaptor.capture());

        assertThat(indexCaptor.getValue().getIndexName()).isEqualTo("liarcas-logs-tenant-a");
        assertThat(equalityFilters(queryCaptor.getValue()))
                .containsEntry("tenantId", "Tenant-A")
                .containsEntry("serviceName", "checkout-service")
                .containsEntry("level", "ERROR");
        assertThat(queryCaptor.getValue().getTrackTotalHits()).isTrue();
    }

    @Test
    void shouldReturnEmptyPageWithoutSearchingWhenTenantIndexIsMissing() {
        when(indexNameUtil.getTenantIndexName("tenant-001")).thenReturn("liarcas-logs-tenant-001");
        when(elasticsearchOperations.indexOps(any(IndexCoordinates.class))).thenReturn(indexOperations);
        when(indexOperations.exists()).thenReturn(false);

        var result = logQueryService.queryLogs("tenant-001", NO_FILTER, 0, 20);

        assertThat(result.content()).isEmpty();
        assertThat(result.totalElements()).isZero();
    }

    @Test
    void shouldRejectInvalidPaginationAndFilters() {
        Instant now = Instant.parse("2026-01-02T00:00:00Z");

        assertInvalid(NO_FILTER, -1, 20, "page must be zero or greater");
        assertInvalid(NO_FILTER, 0, 0, "size must be between 1 and 200");
        assertInvalid(NO_FILTER, 0, 201, "size must be between 1 and 200");
        assertInvalid(NO_FILTER, 50, 200, "maximum result window of 10000");
        assertInvalid(new LogQueryFilter(null, "VERBOSE", null, null), 0, 20, "level must be one of");
        assertInvalid(new LogQueryFilter(null, null, now, now.minusSeconds(1)), 0, 20, "from must not be after to");

        verifyNoInteractions(elasticsearchOperations);
    }

    @Test
    void shouldAllowLastPageInsideResultWindow() {
        when(indexNameUtil.getTenantIndexName("tenant-001")).thenReturn("liarcas-logs-tenant-001");
        when(elasticsearchOperations.indexOps(any(IndexCoordinates.class))).thenReturn(indexOperations);
        when(indexOperations.exists()).thenReturn(false);

        var result = logQueryService.queryLogs("tenant-001", NO_FILTER, 49, 200);

        assertThat(result.page()).isEqualTo(49);
    }

    private void assertInvalid(LogQueryFilter filter, int page, int size, String expectedMessage) {
        assertThatThrownBy(() -> logQueryService.queryLogs("tenant-001", filter, page, size))
                .isInstanceOf(InvalidLogQueryException.class)
                .hasMessageContaining(expectedMessage);
    }

    private Map<String, Object> equalityFilters(CriteriaQuery query) {
        return query.getCriteria().getCriteriaChain().stream()
                .flatMap(criteria -> criteria.getQueryCriteriaEntries().stream()
                        .filter(entry -> entry.getKey() == Criteria.OperationKey.EQUALS)
                        .map(entry -> Map.entry(criteria.getField().getName(), entry.getValue())))
                .collect(Collectors.toMap(Map.Entry::getKey, Map.Entry::getValue));
    }
}
