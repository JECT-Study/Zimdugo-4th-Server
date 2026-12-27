package com.zimdugo.locker.infrastructure.search;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.zimdugo.admin.i18n.LockerContentI18nAdminService;
import com.zimdugo.admin.i18n.LockerContentI18nIndexListener;
import com.zimdugo.admin.i18n.dto.AdminPlaceI18nRequest;
import com.zimdugo.admin.locker.AdminLockerService;
import com.zimdugo.admin.locker.dto.AdminLockerCommand;
import com.zimdugo.admin.translation.LockerReportTranslationDraftGenerator;
import com.zimdugo.common.config.JpaAuditingConfig;
import com.zimdugo.common.i18n.SupportedLanguage;
import com.zimdugo.core.exception.BusinessException;
import com.zimdugo.locker.domain.locker.IndoorOutdoorType;
import com.zimdugo.locker.domain.locker.LockerType;
import com.zimdugo.locker.infrastructure.persistence.LockerDetailEntity;
import com.zimdugo.locker.infrastructure.persistence.LockerDetailRepository;
import com.zimdugo.locker.infrastructure.persistence.LockerDetailUpdateValues;
import com.zimdugo.locker.infrastructure.persistence.LockerEntity;
import com.zimdugo.locker.infrastructure.persistence.LockerRepository;
import com.zimdugo.locker.infrastructure.persistence.LockerTranslationEntity;
import com.zimdugo.locker.infrastructure.persistence.LockerTranslationRepository;
import com.zimdugo.locker.infrastructure.persistence.PlaceEntity;
import com.zimdugo.locker.infrastructure.persistence.PlaceRepository;
import com.zimdugo.locker.infrastructure.persistence.SearchReindexOutboxEntity;
import com.zimdugo.locker.infrastructure.persistence.SearchReindexOutboxRepository;
import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.config.AutowireCapableBeanFactory;
import org.springframework.boot.autoconfigure.ImportAutoConfiguration;
import org.springframework.boot.data.elasticsearch.autoconfigure.DataElasticsearchAutoConfiguration;
import org.springframework.boot.data.elasticsearch.autoconfigure.DataElasticsearchRepositoriesAutoConfiguration;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.elasticsearch.autoconfigure.ElasticsearchClientAutoConfiguration;
import org.springframework.boot.elasticsearch.autoconfigure.ElasticsearchRestClientAutoConfiguration;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.core.io.FileSystemResource;
import org.springframework.data.elasticsearch.core.ElasticsearchOperations;
import org.springframework.data.elasticsearch.core.SearchHit;
import org.springframework.data.elasticsearch.core.query.Criteria;
import org.springframework.data.elasticsearch.core.query.CriteriaQuery;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.images.builder.ImageFromDockerfile;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

/** 관리자 변경이 커밋된 뒤 검색 색인이 DB와 같은 내용이 되는지 진짜 PostGIS와 Elasticsearch로 확인한다. */
@Testcontainers(disabledWithoutDocker = true)
@DataJpaTest(properties = "spring.test.database.replace=NONE")
@Transactional(propagation = Propagation.NOT_SUPPORTED)
@ImportAutoConfiguration({
    ElasticsearchRestClientAutoConfiguration.class,
    ElasticsearchClientAutoConfiguration.class,
    DataElasticsearchAutoConfiguration.class,
    DataElasticsearchRepositoriesAutoConfiguration.class
})
@Import({
    JpaAuditingConfig.class,
    LockerSuggestIndexAvailability.class,
    LockerSuggestIndexSyncService.class,
    SearchReindexOutboxProcessor.class,
    LockerContentI18nIndexListener.class,
    LockerContentI18nAdminService.class,
    AdminLockerService.class
})
class LockerSuggestIndexConsistencyTest {

    private static final Duration BLOCKED_WAIT = Duration.ofSeconds(1);
    private static final ElasticsearchProxy PROXY = startProxy();

    @TestConfiguration
    static class ExecutorConfig {
        /** 운영처럼 다른 스레드에서 색인하되, 커밋한 쪽이 끝날 때까지 기다려 결과를 바로 확인할 수 있게 한다. */
        @Bean
        Executor searchReindexExecutor() {
            return task -> CompletableFuture.runAsync(task).join();
        }
    }

    @Container
    private static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>(
        DockerImageName.parse("postgis/postgis:16-3.4").asCompatibleSubstituteFor("postgres")
    );

    @Container
    private static final GenericContainer<?> ELASTICSEARCH = new GenericContainer<>(
        new ImageFromDockerfile("zimdugo-elasticsearch-test", false)
            .withDockerfile(Path.of("docker/elasticsearch/Dockerfile")))
        .withEnv("discovery.type", "single-node")
        .withEnv("xpack.security.enabled", "false")
        .withEnv("ES_JAVA_OPTS", "-Xms512m -Xmx512m")
        .withExposedPorts(9200)
        .waitingFor(Wait.forHttp("/_cluster/health").forPort(9200).withStartupTimeout(Duration.ofMinutes(3)));

    @Autowired
    private PlaceRepository placeRepository;
    @Autowired
    private LockerRepository lockerRepository;
    @Autowired
    private LockerDetailRepository lockerDetailRepository;
    @Autowired
    private LockerTranslationRepository lockerTranslationRepository;
    @Autowired
    private LockerContentI18nAdminService i18nAdminService;
    @Autowired
    private AdminLockerService adminLockerService;
    @Autowired
    private LockerSuggestIndexSyncService syncService;
    @Autowired
    private SearchReindexOutboxProcessor outboxProcessor;
    @Autowired
    private SearchReindexOutboxRepository outboxRepository;
    @Autowired
    private TransactionTemplate transactionTemplate;
    @Autowired
    private JdbcTemplate jdbcTemplate;
    @Autowired
    private AutowireCapableBeanFactory beanFactory;
    @Autowired
    private ElasticsearchOperations elasticsearchOperations;
    @Autowired
    private DataSource dataSource;
    @MockitoBean
    private LockerReportTranslationDraftGenerator draftGenerator;

    private PlaceEntity place;
    private List<Long> lockerIds;

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        registry.add("spring.jpa.hibernate.ddl-auto", () -> "create");
        registry.add("spring.elasticsearch.uris", () -> {
            PROXY.forwardTo("http://" + ELASTICSEARCH.getHost() + ":" + ELASTICSEARCH.getMappedPort(9200));
            return PROXY.url();
        });
    }

    @AfterAll
    static void stopProxy() {
        PROXY.close();
    }

    @BeforeEach
    void setUp() {
        ResourceDatabasePopulator postgis = new ResourceDatabasePopulator(
            new FileSystemResource("scripts/db/01-postgis.sql"));
        postgis.setSeparator(";;");
        postgis.execute(dataSource);

        PROXY.setDown(false);
        outboxRepository.deleteAll();
        place = savePlace();
        lockerIds = List.of(saveLocker(place), saveLocker(place), saveLocker(place));
        syncService.syncAtStartup();
        assertThat(lockerCounts(place)).containsExactly(3, 3, 3);
    }

    @Test
    void 색인_저장이_실패해도_기존_장소_문서는_남는다() {
        PROXY.beforeNextBulk(() -> {
            throw new IOException("색인 저장 실패");
        });

        i18nAdminService.replacePlace(place.getId(), placeNames("Broken"));

        assertThat(lockerCounts(place)).containsExactly(3, 3, 3);
    }

    @Test
    void 다시_색인하는_동안에도_장소가_검색된다() {
        AtomicInteger visibleWhileSaving = new AtomicInteger(-1);
        PROXY.beforeNextBulk(() -> visibleWhileSaving.set(lockerCounts(place).size()));

        i18nAdminService.replacePlace(place.getId(), placeNames("Renamed"));

        assertThat(visibleWhileSaving).hasValue(3);
        assertThat(englishPlaceNames(place)).containsOnly("Renamed ENGLISH");
    }

    @Test
    void 보관함을_삭제하면_남은_문서의_보관함_수도_줄어든다() {
        adminLockerService.deleteLocker(lockerIds.getFirst());

        assertThat(lockerCounts(place)).containsExactly(2, 2);
    }

    @Test
    void 장소의_마지막_보관함까지_삭제하면_문서가_남지_않는다() {
        lockerIds.forEach(adminLockerService::deleteLocker);

        assertThat(lockerCounts(place)).isEmpty();
    }

    @Test
    void 보관함이_검토_상태로_돌아가면_남은_문서의_보관함_수도_줄어든다() {
        adminLockerService.updateLocker(lockerIds.getFirst(), lockerAt(place));

        assertThat(lockerCounts(place)).containsExactly(2, 2);
    }

    @Test
    void 보관함을_다른_장소로_옮기면_이전_장소와_새_장소가_모두_갱신된다() {
        PlaceEntity newPlace = savePlace();
        Long moved = lockerIds.getFirst();
        saveTranslations(moved);

        adminLockerService.updateLocker(moved, lockerAt(newPlace));
        assertThat(lockerCounts(place)).containsExactly(2, 2);
        assertThat(lockerCounts(newPlace)).isEmpty();

        adminLockerService.approveLocker(moved);
        assertThat(lockerCounts(place)).containsExactly(2, 2);
        assertThat(lockerCounts(newPlace)).containsExactly(1);
    }

    @Test
    void 기동_동기화_중에_바뀐_장소는_새_색인에도_반영된다() {
        PROXY.beforeNextBulk(() -> CompletableFuture.runAsync(() -> {
            i18nAdminService.replacePlace(place.getId(), placeNames("During Sync"));
            adminLockerService.deleteLocker(lockerIds.getFirst());
        }).get(30, TimeUnit.SECONDS));

        syncService.syncAtStartup();

        assertThat(englishPlaceNames(place)).containsOnly("During Sync ENGLISH");
        assertThat(lockerCounts(place)).containsExactly(2, 2);
    }

    @Test
    void alias_전환_응답만_실패해도_검색과_이후_갱신이_계속된다() {
        PROXY.loseNextAliasResponse();
        assertThatThrownBy(syncService::syncAtStartup).isInstanceOf(BusinessException.class);

        assertThat(lockerCounts(place)).containsExactly(3, 3, 3);

        i18nAdminService.replacePlace(place.getId(), placeNames("After Switch"));
        assertThat(englishPlaceNames(place)).hasSize(3).containsOnly("After Switch ENGLISH");

        syncService.syncAtStartup();
        assertThat(englishPlaceNames(place)).hasSize(3).containsOnly("After Switch ENGLISH");
    }

    @Test
    void 같은_장소를_동시에_바꿔도_마지막에_커밋된_내용이_색인에_남는다() throws Exception {
        AtomicReference<CompletableFuture<Void>> later = new AtomicReference<>();
        PROXY.beforeNextBulk(() -> {
            // 먼저 시작한 갱신이 옛 값을 읽고 저장하기 직전에 나중 변경이 커밋되는 순서를 만든다.
            later.set(CompletableFuture.runAsync(() ->
                i18nAdminService.replacePlace(place.getId(), placeNames("Later"))));
            waitUntilDoneOrBlocked(later.get());
        });

        i18nAdminService.replacePlace(place.getId(), placeNames("Earlier"));
        later.get().get(30, TimeUnit.SECONDS);

        assertThat(englishPlaceNames(place)).containsOnly("Later ENGLISH");
    }

    @Test
    void 재색인_요청은_업무_변경과_함께_저장되고_함께_취소된다() {
        transactionTemplate.executeWithoutResult(status -> {
            i18nAdminService.replacePlace(place.getId(), placeNames("Rolled Back"));
            status.setRollbackOnly();
        });
        assertThat(outboxRepository.findAll()).isEmpty();

        PROXY.setDown(true);
        i18nAdminService.replacePlace(place.getId(), placeNames("Committed"));
        assertThat(outboxRepository.findAll())
            .extracting(SearchReindexOutboxEntity::getPlaceId)
            .containsExactly(place.getId());
    }

    @Test
    void 색인에_실패한_요청은_남아_있다가_다시_시도해_반영된다() {
        PROXY.setDown(true);
        i18nAdminService.replacePlace(place.getId(), placeNames("Retried"));

        SearchReindexOutboxEntity failed = outboxRepository.findAll().getFirst();
        assertThat(failed.getAttempts()).isEqualTo(1);
        assertThat(failed.getNextAttemptAt()).isAfter(Instant.now());

        PROXY.setDown(false);
        outboxProcessor.trigger();
        assertThat(englishPlaceNames(place)).doesNotContain("Retried ENGLISH");

        makeDue();
        outboxProcessor.trigger();
        assertThat(englishPlaceNames(place)).containsOnly("Retried ENGLISH");
        assertThat(outboxRepository.findAll()).isEmpty();
    }

    @Test
    void 재시도_간격은_늘어나다가_1분에서_멈춘다() {
        PROXY.setDown(true);
        i18nAdminService.replacePlace(place.getId(), placeNames("Failing"));

        for (long expected : List.of(5L, 10L, 20L, 40L, 60L, 60L)) {
            assertThat(secondsUntilNextAttempt()).isBetween(expected - 3, expected);
            makeDue();
            outboxProcessor.trigger();
        }
    }

    @Test
    void 처리하는_동안_들어온_요청은_지워지지_않는다() {
        PROXY.beforeNextBulk(() -> {
            // 다른 인스턴스가 커밋했지만 아직 처리하지 못한 요청
            outboxRepository.request(place.getId());
        });

        i18nAdminService.replacePlace(place.getId(), placeNames("First"));

        assertThat(outboxRepository.findAll()).hasSize(1);
        outboxProcessor.trigger();
        assertThat(outboxRepository.findAll()).isEmpty();
    }

    @Test
    void 다른_인스턴스가_먼저_끝낸_뒤_옛_값으로_덮어도_다시_맞춰진다() {
        // 잠금을 함께 쓰지 않는 다른 인스턴스가 나중 변경을 먼저 끝낸다.
        SearchReindexOutboxProcessor anotherInstance = new SearchReindexOutboxProcessor(
            outboxRepository, beanFactory.createBean(LockerSuggestIndexSyncService.class), Runnable::run);
        PROXY.beforeNextBulk(() -> CompletableFuture.runAsync(() -> {
            transactionTemplate.executeWithoutResult(status -> {
                jdbcTemplate.update("UPDATE place_translations SET name = 'Later ENGLISH'"
                    + " WHERE place_id = ? AND language_code = 'en'", place.getId());
                outboxRepository.request(place.getId());
            });
            anotherInstance.trigger();
        }).get(30, TimeUnit.SECONDS));

        i18nAdminService.replacePlace(place.getId(), placeNames("Earlier"));
        assertThat(englishPlaceNames(place)).containsOnly("Earlier ENGLISH");

        outboxProcessor.trigger();
        assertThat(englishPlaceNames(place)).containsOnly("Later ENGLISH");
        assertThat(outboxRepository.findAll()).isEmpty();
    }

    private static void waitUntilDoneOrBlocked(CompletableFuture<Void> future) throws Exception {
        try {
            future.get(BLOCKED_WAIT.toMillis(), TimeUnit.MILLISECONDS);
        } catch (TimeoutException ignored) {
            // 앞선 갱신이 끝나기를 기다리는 중이면 그대로 진행한다.
        }
    }

    private void makeDue() {
        jdbcTemplate.update("UPDATE search_reindex_outbox SET next_attempt_at = now()");
    }

    private long secondsUntilNextAttempt() {
        Instant nextAttemptAt = outboxRepository.findAll().getFirst().getNextAttemptAt();
        return Math.round(Duration.between(Instant.now(), nextAttemptAt).toMillis() / 1000.0);
    }

    private static ElasticsearchProxy startProxy() {
        try {
            return new ElasticsearchProxy();
        } catch (IOException exception) {
            throw new IllegalStateException(exception);
        }
    }

    private List<Integer> lockerCounts(PlaceEntity target) {
        return documents(target).stream().map(LockerSuggestDocument::getLockerCount).toList();
    }

    private List<String> englishPlaceNames(PlaceEntity target) {
        return documents(target).stream()
            .map(document -> document.getLocalizedPlaceNames().get("english"))
            .toList();
    }

    private List<LockerSuggestDocument> documents(PlaceEntity target) {
        return elasticsearchOperations.search(
            new CriteriaQuery(new Criteria("placeId").is(target.getId())),
            LockerSuggestDocument.class
        ).stream().map(SearchHit::getContent).toList();
    }

    private PlaceEntity savePlace() {
        return placeRepository.save(new PlaceEntity("장소 " + UUID.randomUUID(), 37.55, 126.97, "서울 중구"));
    }

    private Long saveLocker(PlaceEntity target) {
        LockerEntity locker = lockerRepository.save(
            new LockerEntity("보관함", "서울 중구", 37.55, 126.97, target));
        lockerDetailRepository.save(new LockerDetailEntity(locker, new LockerDetailUpdateValues(
            LockerType.ETC, IndoorOutdoorType.INDOOR, null, null, null, null, Set.of(), null, null, null)));
        return locker.getId();
    }

    private void saveTranslations(Long lockerId) {
        LockerEntity locker = lockerRepository.findById(lockerId).orElseThrow();
        lockerTranslationRepository.saveAll(SupportedLanguage.translationTargets().stream()
            .map(language -> new LockerTranslationEntity(locker, language, "Locker", "Seoul"))
            .toList());
    }

    private AdminPlaceI18nRequest placeNames(String prefix) {
        return new AdminPlaceI18nRequest(
            SupportedLanguage.translationTargets().stream()
                .map(language -> new AdminPlaceI18nRequest.Translation(language, prefix + " " + language, "Seoul"))
                .toList(),
            List.of()
        );
    }

    private AdminLockerCommand lockerAt(PlaceEntity target) {
        return new AdminLockerCommand(
            "보관함", "서울 중구", 37.55, 126.97, target.getId(), LockerType.ETC, IndoorOutdoorType.INDOOR,
            null, null, null, null, Set.of(), null, null, null, List.of()
        );
    }
}
