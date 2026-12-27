package com.zimdugo.locker.domain.detail;

import java.time.Duration;
import java.time.LocalDateTime;

public record LockerRealtimeAvailability(
    int smallAvailableCount,
    int mediumAvailableCount,
    int largeAvailableCount,
    LocalDateTime fetchedAt,
    LocalDateTime oldestFetchedAt
) {
    /*
     * 동기화는 5분마다 돌고 한 회차는 1분 안에 끝나므로 정상일 때 수량은 6분보다 오래되지 않는다.
     * 한 회차가 실패하면 12분까지 늘고, 배포로 멈추는 시간을 더해 15분을 기준으로 한다.
     */
    private static final Duration STALE_AFTER = Duration.ofMinutes(15);

    public boolean isAvailable() {
        return smallAvailableCount > 0 || mediumAvailableCount > 0 || largeAvailableCount > 0;
    }

    /** 합친 수량 가운데 가장 오래된 값을 기준으로, 오래된 수량이 되기까지 남은 시간을 초로 돌려준다. 이미 지났으면 0이다. */
    public long secondsUntilStale(LocalDateTime now) {
        return Math.max(0, Duration.between(now, oldestFetchedAt.plus(STALE_AFTER)).toSeconds());
    }
}
