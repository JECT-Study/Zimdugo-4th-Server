package com.zimdugo.auth.domain;

import java.time.Instant;

/**
 * 재발급 요청을 처리한 결과. 받아 준 경우에만 현재 refresh token의 jti와 발급 시각이 있다.
 */
public record RefreshTokenRotation(
    Status status,
    String jti,
    Instant issuedAt
) {

    public enum Status {
        /** 새 토큰으로 교체했다. */
        ROTATED,
        /** 방금 교체한 세션이라 다시 교체하지 않고 현재 토큰을 돌려준다. */
        WITHIN_GRACE,
        /** 이미 쓴 토큰이 유예가 지난 뒤 다시 와서 세션을 폐기했다. */
        REUSED,
        /** 로그아웃, 폐기, 만료로 세션이 없다. */
        NOT_FOUND
    }
}
