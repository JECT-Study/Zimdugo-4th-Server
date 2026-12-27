package com.zimdugo.locker.application.search;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.BDDMockito.given;

import com.zaxxer.hikari.HikariDataSource;
import com.zimdugo.common.i18n.AcceptLanguageResolver;
import com.zimdugo.common.i18n.CurrentRequestLanguage;
import com.zimdugo.locker.application.pin.LockerPinAssembler;
import com.zimdugo.locker.application.pin.LockerPinClusterer;
import com.zimdugo.locker.application.pin.LockerPinQuery;
import com.zimdugo.locker.application.pin.LockerPinQueryService;
import com.zimdugo.locker.application.pin.LockerSearchPinAssembler;
import com.zimdugo.locker.application.result.search.LockerSearchResult;
import com.zimdugo.locker.application.suggest.LockerSuggestQueryService;
import com.zimdugo.locker.domain.favorite.FavoriteLockerReader;
import com.zimdugo.locker.domain.locker.LockerType;
import com.zimdugo.locker.domain.locker.NearbyLockerPlaceReader;
import com.zimdugo.locker.domain.place.LockerPlaceLockerReader;
import com.zimdugo.locker.domain.search.LockerSearchCandidate;
import com.zimdugo.locker.domain.search.LockerSearchCandidateReader;
import com.zimdugo.locker.domain.search.LockerSearchCandidateResult;
import com.zimdugo.locker.domain.search.LockerSearchFilter;
import com.zimdugo.locker.domain.search.LockerSearchMatchSource;
import com.zimdugo.locker.infrastructure.adapter.SearchKeywordOutboxStoreAdapter;
import com.zimdugo.locker.infrastructure.persistence.SearchKeywordOutboxRepository;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** 커넥션 풀을 2개로 줄여, 검색 요청이 Elasticsearch를 기다리는 동안 커넥션을 쥐지 않는지 확인한다. */
@DataJpaTest(properties = {
    "spring.datasource.url=jdbc:h2:mem:search-connection-usage;DB_CLOSE_DELAY=-1",
    "spring.datasource.hikari.maximum-pool-size=2",
    "spring.datasource.hikari.connection-timeout=2000",
    "search.result-limit=50",
    "search.suggest-limit=20"
})
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Transactional(propagation = Propagation.NOT_SUPPORTED)
@Import({
    LockerSearchResultQueryService.class,
    LockerSearchDisplayQueryService.class,
    LockerSearchTargetQueryService.class,
    LockerSearchTargetAssembler.class,
    LockerSuggestQueryService.class,
    LockerPinQueryService.class,
    LockerPinAssembler.class,
    LockerSearchPinAssembler.class,
    LockerPinClusterer.class,
    SearchKeywordEventCommandService.class,
    SearchKeywordOutboxStoreAdapter.class,
    CurrentRequestLanguage.class,
    AcceptLanguageResolver.class
})
class LockerSearchConnectionUsageTest {

    private static final int POOL_SIZE = 2;
    private static final int CONCURRENT_SEARCHES = 8;
    private static final long BARRIER_TIMEOUT_SECONDS = 10;
    private static final double LATITUDE = 37.55;
    private static final double LONGITUDE = 126.93;
    private static final String KEYWORD = "신촌";

    @Autowired
    private LockerSearchResultQueryService searchResultQueryService;
    @Autowired
    private LockerSuggestQueryService suggestQueryService;
    @Autowired
    private LockerPinQueryService pinQueryService;
    @Autowired
    private SearchKeywordOutboxRepository outboxRepository;
    @Autowired
    private DataSource dataSource;

    @MockitoBean
    private LockerSearchCandidateReader candidateReader;
    @MockitoBean
    private LockerPlaceLockerReader placeLockerReader;
    @MockitoBean
    private FavoriteLockerReader favoriteLockerReader;
    @MockitoBean
    private NearbyLockerPlaceReader nearbyLockerPlaceReader;

    private HikariDataSource pool;

    @BeforeEach
    void setUp() throws SQLException {
        pool = dataSource.unwrap(HikariDataSource.class);
        outboxRepository.deleteAll();
    }

    @Test
    @DisplayName("풀 크기보다 많은 검색이 동시에 Elasticsearch를 기다려도 서로 막지 않는다")
    void concurrentSearchesDoNotBlockEachOther() throws Exception {
        CyclicBarrier allSearching = new CyclicBarrier(CONCURRENT_SEARCHES);
        givenSearchRuns(() -> allSearching.await(BARRIER_TIMEOUT_SECONDS, TimeUnit.SECONDS));

        List<Future<LockerSearchResult>> searches = new ArrayList<>();
        try (ExecutorService executor = Executors.newFixedThreadPool(CONCURRENT_SEARCHES)) {
            for (int i = 0; i < CONCURRENT_SEARCHES; i++) {
                searches.add(executor.submit(this::search));
            }
        }

        assertThat(searches).allSatisfy(search -> assertThat(search.get().count()).isEqualTo(1));
        assertThat(outboxRepository.count()).isEqualTo(CONCURRENT_SEARCHES);
    }

    @Test
    @DisplayName("검색, 자동완성, 키워드 핀 조회는 트랜잭션과 커넥션 없이 Elasticsearch를 호출한다")
    void callsElasticsearchWithoutTransactionOrConnection() {
        List<String> usages = new ArrayList<>();
        givenSearchRuns(() -> usages.add("transaction=" + TransactionSynchronizationManager.isActualTransactionActive()
            + ", connections=" + pool.getHikariPoolMXBean().getActiveConnections()));

        search();
        suggestQueryService.getSuggestions(LATITUDE, LONGITUDE, KEYWORD);
        pinQueryService.getPins(null, new LockerPinQuery(
            37.54, 126.92, 37.56, 126.94, 16.0, LATITUDE, LONGITUDE, KEYWORD, null, null, null
        ));

        assertThat(usages).hasSize(3).containsOnly("transaction=false, connections=0");
    }

    @Test
    @DisplayName("커넥션을 얻지 못해 검색어를 기록하지 못해도 검색 결과를 반환한다")
    void returnsResultsWhenKeywordCannotBeRecorded() throws Exception {
        givenSearchRuns(() -> { });
        List<Connection> heldConnections = new ArrayList<>();
        try {
            for (int i = 0; i < POOL_SIZE; i++) {
                heldConnections.add(pool.getConnection());
            }

            assertThat(search().count()).isEqualTo(1);
        } finally {
            for (Connection connection : heldConnections) {
                connection.close();
            }
        }

        assertThat(outboxRepository.count()).isZero();
    }

    private LockerSearchResult search() {
        return searchResultQueryService.getSearchResults(
            null, LATITUDE, LONGITUDE, KEYWORD, LockerSearchFilter.empty()
        );
    }

    private void givenSearchRuns(ElasticsearchCall call) {
        given(candidateReader.search(anyDouble(), anyDouble(), anyString(), any(), anyInt())).willAnswer(invocation -> {
            call.run();
            return LockerSearchCandidateResult.name(List.of(candidate()));
        });
    }

    private LockerSearchCandidate candidate() {
        return new LockerSearchCandidate(
            10L, "신촌역 보관함", "서울 서대문구 신촌로 1", LockerType.SUBWAY_STATION, 1000,
            LocalDateTime.of(2026, 8, 8, 12, 0), 100L, "신촌역", Set.of(LockerSearchMatchSource.PLACE_NAME),
            1, 100, LATITUDE, LONGITUDE, LATITUDE, LONGITUDE, 1.0F
        );
    }

    @FunctionalInterface
    private interface ElasticsearchCall {
        void run() throws Exception;
    }
}
