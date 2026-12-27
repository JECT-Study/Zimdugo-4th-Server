package com.zimdugo.locker.entrypoint.dto.response.detail;

import com.zimdugo.locker.application.result.detail.LockerRealtimeAvailabilityResult;
import io.swagger.v3.oas.annotations.media.Schema;
import java.time.LocalDateTime;

public record LockerRealtimeAvailabilityResponse(
    @Schema(description = "소형, 중형, 대형 가운데 하나라도 남아 있는지 여부", example = "true")
    boolean isAvailable,
    @Schema(description = "소형 잔여 수량. 이 보관함에 연결된 칸을 모두 더한 값", example = "3")
    int smallAvailableCount,
    @Schema(description = "중형 잔여 수량", example = "2")
    int mediumAvailableCount,
    @Schema(description = "대형 잔여 수량", example = "1")
    int largeAvailableCount,
    @Schema(description = "더한 수량 가운데 가장 최근에 수집한 시각(서울 시각)", example = "2026-08-13T10:00:00")
    LocalDateTime fetchedAt,
    @Schema(description = "더한 수량 가운데 가장 오래전에 수집한 시각(서울 시각)", example = "2026-08-13T09:55:00")
    LocalDateTime oldestFetchedAt,
    @Schema(
        description = "응답 시점부터 수량이 오래된 값이 되기까지 남은 초. "
            + "가장 오래된 수집 시각에서 15분이 지나면 0이고, 0이면 수량 확인이 필요하다.",
        example = "600",
        minimum = "0"
    )
    long secondsUntilStale
) {
    static LockerRealtimeAvailabilityResponse from(LockerRealtimeAvailabilityResult result) {
        if (result == null) {
            return null;
        }
        return new LockerRealtimeAvailabilityResponse(
            result.isAvailable(), result.smallAvailableCount(), result.mediumAvailableCount(),
            result.largeAvailableCount(), result.fetchedAt(), result.oldestFetchedAt(), result.secondsUntilStale()
        );
    }
}
