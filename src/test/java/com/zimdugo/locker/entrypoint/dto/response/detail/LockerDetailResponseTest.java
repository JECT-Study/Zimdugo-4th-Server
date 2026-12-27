package com.zimdugo.locker.entrypoint.dto.response.detail;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.zimdugo.common.config.JacksonConfig;
import com.zimdugo.locker.application.result.detail.LockerDetailResult;
import com.zimdugo.locker.application.result.detail.LockerRealtimeAvailabilityResult;
import java.time.LocalDateTime;
import java.util.List;
import org.junit.jupiter.api.Test;

class LockerDetailResponseTest {

    private final ObjectMapper objectMapper = new JacksonConfig().objectMapper();

    @Test
    void serializesRealtimeAvailabilityForMappedLocker() throws Exception {
        LocalDateTime fetchedAt = LocalDateTime.of(2026, 8, 13, 10, 0);
        LockerDetailResult result = LockerDetailResult.builder()
            .lockerId(10L)
            .lockerName("신촌역 보관함")
            .realtimeAvailability(new LockerRealtimeAvailabilityResult(
                true, 3, 2, 1, fetchedAt, fetchedAt.minusMinutes(5), 600
            ))
            .build();

        JsonNode json = objectMapper.valueToTree(LockerDetailResponse.from(result));

        assertThat(json.at("/realtimeAvailability/isAvailable").booleanValue()).isTrue();
        assertThat(json.at("/realtimeAvailability/smallAvailableCount").intValue()).isEqualTo(3);
        assertThat(json.at("/realtimeAvailability/mediumAvailableCount").intValue()).isEqualTo(2);
        assertThat(json.at("/realtimeAvailability/largeAvailableCount").intValue()).isEqualTo(1);
        assertThat(json.at("/realtimeAvailability/fetchedAt").textValue()).isEqualTo("2026-08-13T10:00:00");
        assertThat(json.at("/realtimeAvailability/oldestFetchedAt").textValue()).isEqualTo("2026-08-13T09:55:00");
        assertThat(json.at("/realtimeAvailability/secondsUntilStale").longValue()).isEqualTo(600);
    }

    @Test
    void omitsRealtimeAvailabilityForUnmappedLocker() {
        LockerDetailResult result = LockerDetailResult.builder()
            .lockerId(10L)
            .lockerName("신촌역 보관함")
            .build();

        JsonNode json = objectMapper.valueToTree(LockerDetailResponse.from(result));

        assertThat(json.has("realtimeAvailability")).isFalse();
    }

    @Test
    void serializesAllImagesAndKeepsFirstImageForCompatibility() {
        LockerDetailResult result = LockerDetailResult.builder()
            .lockerId(10L)
            .imageUrls(List.of("https://cdn.example.com/first.jpg", "https://cdn.example.com/second.jpg"))
            .build();

        JsonNode json = objectMapper.valueToTree(LockerDetailResponse.from(result));

        assertThat(json.at("/imageUrls/0").textValue()).isEqualTo("https://cdn.example.com/first.jpg");
        assertThat(json.at("/imageUrls/1").textValue()).isEqualTo("https://cdn.example.com/second.jpg");
        assertThat(json.at("/imageUrl").textValue()).isEqualTo("https://cdn.example.com/first.jpg");
    }

    @Test
    void serializesDistanceFromRequestedLocation() {
        LockerDetailResult result = LockerDetailResult.builder()
            .lockerId(10L)
            .distanceMeters(42L)
            .build();

        JsonNode json = objectMapper.valueToTree(LockerDetailResponse.from(result));

        assertThat(json.at("/distanceMeters").longValue()).isEqualTo(42L);
    }
}
