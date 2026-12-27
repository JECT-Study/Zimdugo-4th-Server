package com.zimdugo.auth.domain;

import java.time.Duration;

public interface RefreshTokenRepository {

    void save(Long userId, String sid, String rawToken, Duration ttl);

    /**
     * 요청 토큰의 비교와 교체를 한 번에 처리한다. 세션이 없으면 새로 만들지 않는다.
     */
    RefreshTokenRotation rotate(
        Long userId,
        String sid,
        String presentedToken,
        IssuedRefreshToken nextToken,
        Duration grace
    );

    void delete(Long userId, String sid);

    void deleteAllByUserId(Long userId);
}
