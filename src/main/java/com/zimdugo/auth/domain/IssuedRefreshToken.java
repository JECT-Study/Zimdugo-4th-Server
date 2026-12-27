package com.zimdugo.auth.domain;

import java.time.Duration;
import java.time.Instant;

public record IssuedRefreshToken(
    String value,
    String jti,
    Instant issuedAt,
    Duration ttl
) {
}
