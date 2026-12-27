package com.zimdugo.auth.infrastructure.persistence;

import static org.assertj.core.api.Assertions.assertThat;

import com.zimdugo.auth.domain.IssuedRefreshToken;
import com.zimdugo.auth.domain.RefreshTokenRotation;
import com.zimdugo.auth.domain.RefreshTokenRotation.Status;
import java.time.Duration;
import java.time.Instant;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.redis.test.autoconfigure.DataRedisTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

@DataRedisTest
@Testcontainers(disabledWithoutDocker = true)
@Import({
    RedisRefreshTokenRepository.class,
    RedisRefreshTokenRepositoryTest.TestConfig.class
})
class RedisRefreshTokenRepositoryTest {

    @Container
    static GenericContainer<?> redis =
        new GenericContainer<>("redis:7-alpine").withExposedPorts(6379);

    @DynamicPropertySource
    static void redisProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.data.redis.host", redis::getHost);
        registry.add("spring.data.redis.port", () -> redis.getMappedPort(6379));
    }

    @Autowired
    private RedisRefreshTokenRepository repository;

    @Autowired
    private StringRedisTemplate redisTemplate;

    @BeforeEach
    void setUp() {
        redisTemplate.getConnectionFactory().getConnection().serverCommands().flushAll();
    }

    @Test
    @DisplayName("Refresh token is stored as hash, not raw value")
    void save_storesHashNotRawToken() {
        String rawToken = "raw-refresh-token-value";
        repository.save(1L, "sid-1", rawToken, Duration.ofDays(30));

        String stored = redisTemplate.opsForValue().get("auth:rt:1:sid-1");
        assertThat(stored).isNotNull();
        assertThat(stored).isNotEqualTo(rawToken);
    }

    @Test
    @DisplayName("rotate keeps only a short-lived record without the raw token")
    void rotate_keepsShortLivedRecordWithoutRawToken() {
        repository.save(1L, "sid-1", "first", Duration.ofDays(30));

        assertThat(rotate("sid-1", "first", "second").status()).isEqualTo(Status.ROTATED);

        assertThat(redisTemplate.getExpire("auth:rt-grace:1:sid-1")).isBetween(1L, 30L);
        assertThat(redisTemplate.opsForHash().entries("auth:rt-grace:1:sid-1"))
            .containsOnlyKeys("previous", "current", "jti", "issuedAt")
            .doesNotContainValue("first")
            .doesNotContainValue("second");
    }

    @Test
    @DisplayName("rotate never creates a missing session")
    void rotate_doesNotCreateMissingSession() {
        assertThat(rotate("sid-1", "first", "second").status()).isEqualTo(Status.NOT_FOUND);

        assertThat(redisTemplate.keys("*")).isEmpty();
    }

    @Test
    @DisplayName("delete removes one session token")
    void delete_removesToken() {
        repository.save(1L, "sid-1", "token", Duration.ofDays(30));
        rotate("sid-1", "token", "next");

        repository.delete(1L, "sid-1");

        assertThat(redisTemplate.keys("*")).isEmpty();
    }

    @Test
    @DisplayName("deleteAllByUserId removes all tokens for that user only")
    void deleteAllByUserId_removesAllUserTokens() {
        repository.save(1L, "sid-1", "token-1", Duration.ofDays(30));
        repository.save(1L, "sid-2", "token-2", Duration.ofDays(30));
        repository.save(2L, "sid-3", "token-3", Duration.ofDays(30));
        rotate("sid-1", "token-1", "next");

        repository.deleteAllByUserId(1L);

        assertThat(redisTemplate.keys("*")).containsExactly("auth:rt:2:sid-3");
    }

    private RefreshTokenRotation rotate(String sid, String presentedToken, String nextToken) {
        return repository.rotate(
            1L,
            sid,
            presentedToken,
            new IssuedRefreshToken(nextToken, "jti", Instant.now(), Duration.ofDays(30)),
            Duration.ofSeconds(30)
        );
    }

    @TestConfiguration
    static class TestConfig {
        @Bean
        PasswordEncoder passwordEncoder() {
            return new BCryptPasswordEncoder();
        }
    }
}
