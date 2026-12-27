package com.zimdugo.locker.domain.detail;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.LocalDateTime;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class LockerRealtimeAvailabilityTest {

    @Test
    void reportsAvailableWithoutAddingCounts() {
        LockerRealtimeAvailability availability = new LockerRealtimeAvailability(
            Integer.MAX_VALUE,
            Integer.MAX_VALUE,
            0,
            LocalDateTime.of(2026, 8, 13, 10, 0),
            LocalDateTime.of(2026, 8, 13, 10, 0)
        );

        assertThat(availability.isAvailable()).isTrue();
    }

    @ParameterizedTest
    @CsvSource({
        "2026-08-13T10:00:00, 600",
        "2026-08-13T10:09:59, 1",
        "2026-08-13T10:10:00, 0",
        "2026-08-13T12:00:00, 0"
    })
    @DisplayName("가장 오래된 수집 시각에서 15분까지 남은 시간을 초로 알려 준다")
    void countsSecondsFromOldestFetchedAt(LocalDateTime now, long expectedSeconds) {
        LockerRealtimeAvailability availability = new LockerRealtimeAvailability(
            1, 1, 1, LocalDateTime.of(2026, 8, 13, 10, 0), LocalDateTime.of(2026, 8, 13, 9, 55)
        );

        assertThat(availability.secondsUntilStale(now)).isEqualTo(expectedSeconds);
    }
}
