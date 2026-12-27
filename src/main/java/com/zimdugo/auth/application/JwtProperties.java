package com.zimdugo.auth.application;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

@ConfigurationProperties(prefix = "jwt")
public record JwtProperties(
    String secret,
    long accessTokenExpirationSeconds,
    long refreshTokenExpirationSeconds,
    @DefaultValue("30") long refreshTokenGraceSeconds
) {
}
