package com.zimdugo.locker.infrastructure.persistence;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;

import com.zimdugo.common.config.JpaAuditingConfig;
import com.zimdugo.locker.domain.locker.IndoorOutdoorType;
import com.zimdugo.locker.domain.locker.LockerType;
import com.zimdugo.locker.domain.realtime.LockerRealtimeAvailabilitySnapshot;
import com.zimdugo.locker.infrastructure.adapter.LockerRealtimeAvailabilityStoreAdapter;
import com.zimdugo.locker.infrastructure.projection.LockerDetailQueryProjection;
import jakarta.persistence.EntityManager;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

@Testcontainers(disabledWithoutDocker = true)
@DataJpaTest(properties = "spring.test.database.replace=NONE")
@Import({JpaAuditingConfig.class, LockerRealtimeAvailabilityStoreAdapter.class})
class LockerRealtimeAvailabilityRepositoryTest {

    private static final LocalDateTime EARLIER = LocalDateTime.of(2026, 8, 13, 9, 0);
    private static final LocalDateTime LATER = LocalDateTime.of(2026, 8, 13, 10, 0);

    @Container
    private static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>(
        DockerImageName.parse("postgis/postgis:16-3.4").asCompatibleSubstituteFor("postgres")
    );

    @DynamicPropertySource
    static void databaseProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        registry.add("spring.jpa.hibernate.ddl-auto", () -> "create");
    }

    @Autowired
    private LockerRealtimeAvailabilityStoreAdapter storeAdapter;

    @Autowired
    private LockerRealtimeMappingRepository mappingRepository;

    @Autowired
    private LockerRealtimeAvailabilityRepository availabilityRepository;

    @Autowired
    private LockerRepository lockerRepository;

    @Autowired
    private LockerDetailRepository lockerDetailRepository;

    @Autowired
    private PlaceRepository placeRepository;

    @Autowired
    private EntityManager entityManager;

    @Test
    @DisplayName("이번 회차에서 빠진 보관함은 예전 수량과 예전 수집 시각을 그대로 둔다")
    void keepsPreviousValueAndTimeForMissingSnapshot() {
        mappingRepository.save(new LockerRealtimeMappingEntity("TL1", 1L));
        mappingRepository.save(new LockerRealtimeMappingEntity("TL2", 1L));
        storeAdapter.saveMapped(List.of(snapshot("TL1", 5), snapshot("TL2", 5)), EARLIER);
        flushAndClear();

        storeAdapter.saveMapped(List.of(snapshot("TL1", 7)), LATER);
        flushAndClear();

        assertThat(availabilityRepository.findAll())
            .extracting(
                LockerRealtimeAvailabilityEntity::getExternalLockerId,
                LockerRealtimeAvailabilityEntity::getSmallAvailableCount,
                LockerRealtimeAvailabilityEntity::getFetchedAt
            )
            .containsExactlyInAnyOrder(
                tuple("TL1", 7, LATER),
                tuple("TL2", 5, EARLIER)
            );
    }

    @Test
    @DisplayName("여러 칸을 합친 상세 조회는 가장 최근 시각과 가장 오래된 시각을 함께 돌려준다")
    void detailReturnsNewestAndOldestFetchedAt() {
        Long lockerId = saveLocker();
        mappingRepository.save(new LockerRealtimeMappingEntity("TL1", lockerId));
        mappingRepository.save(new LockerRealtimeMappingEntity("TL2", lockerId));
        storeAdapter.saveMapped(List.of(snapshot("TL1", 5), snapshot("TL2", 5)), EARLIER);
        flushAndClear();
        storeAdapter.saveMapped(List.of(snapshot("TL1", 7)), LATER);
        flushAndClear();

        LockerDetailQueryProjection detail = findDetail(lockerId);

        assertThat(detail.getSmallAvailableCount()).isEqualTo(12);
        assertThat(detail.getRealtimeFetchedAt()).isEqualTo(LATER);
        assertThat(detail.getRealtimeOldestFetchedAt()).isEqualTo(EARLIER);
    }

    @Test
    @DisplayName("실시간 수량이 없는 보관함은 두 시각이 모두 비어 있다")
    void detailReturnsNoFetchedAtWithoutAvailability() {
        Long lockerId = saveLocker();
        flushAndClear();

        LockerDetailQueryProjection detail = findDetail(lockerId);

        assertThat(detail.getRealtimeFetchedAt()).isNull();
        assertThat(detail.getRealtimeOldestFetchedAt()).isNull();
    }

    private Long saveLocker() {
        PlaceEntity place = placeRepository.save(new PlaceEntity("서울역", 37.55, 126.97, "서울 중구"));
        LockerEntity locker = lockerRepository.save(
            new LockerEntity("서울역 보관함", "서울 중구", 37.55, 126.97, place)
        );
        lockerDetailRepository.save(new LockerDetailEntity(locker, new LockerDetailUpdateValues(
            LockerType.SUBWAY_STATION, IndoorOutdoorType.INDOOR, null, null,
            1000, 3000, Set.of(), null, null, null
        )));
        return locker.getId();
    }

    private LockerDetailQueryProjection findDetail(Long lockerId) {
        return lockerRepository.findDetailById(lockerId, null, "ko", 37.55, 126.97).orElseThrow();
    }

    private LockerRealtimeAvailabilitySnapshot snapshot(String externalLockerId, int smallAvailableCount) {
        return new LockerRealtimeAvailabilitySnapshot(externalLockerId, smallAvailableCount, 0, 0);
    }

    private void flushAndClear() {
        entityManager.flush();
        entityManager.clear();
    }
}
