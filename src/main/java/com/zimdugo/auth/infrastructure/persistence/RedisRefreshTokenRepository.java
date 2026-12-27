package com.zimdugo.auth.infrastructure.persistence;

import com.zimdugo.auth.domain.IssuedRefreshToken;
import com.zimdugo.auth.domain.RefreshTokenRepository;
import com.zimdugo.auth.domain.RefreshTokenRotation;
import com.zimdugo.core.exception.BusinessException;
import com.zimdugo.core.exception.ErrorCode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Set;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.stereotype.Repository;

@Slf4j
@Repository
@RequiredArgsConstructor
public class RedisRefreshTokenRepository implements RefreshTokenRepository {

    private static final String SESSION_KEY_PREFIX = "auth:rt:";
    // 이전 배포의 사용자별 삭제 패턴(auth:rt:{userId}:*)에 걸리지 않는 이름을 쓴다.
    private static final String GRACE_KEY_PREFIX = "auth:rt-grace:";
    private static final RedisScript<?> ROTATE_SCRIPT =
        RedisScript.of(new ClassPathResource("redis/rotate-refresh-token.lua"), List.class);

    private final StringRedisTemplate stringRedisTemplate;

    @Override
    public void save(Long userId, String sid, String rawToken, Duration ttl) {
        String key = rtKey(userId, sid);
        stringRedisTemplate.opsForValue().set(key, hash(rawToken), ttl);
        log.info("RefreshToken이 저장되었습니다. key={}", key);
    }

    @Override
    public RefreshTokenRotation rotate(
        Long userId,
        String sid,
        String presentedToken,
        IssuedRefreshToken nextToken,
        Duration grace
    ) {
        Object reply = stringRedisTemplate.execute(
            ROTATE_SCRIPT,
            List.of(rtKey(userId, sid), graceKey(userId, sid)),
            hash(presentedToken),
            hash(nextToken.value()),
            nextToken.jti(),
            String.valueOf(nextToken.issuedAt().getEpochSecond()),
            String.valueOf(nextToken.ttl().toSeconds()),
            String.valueOf(grace.toSeconds())
        );
        RefreshTokenRotation rotation = toRotation(reply);
        log.info("RefreshToken 재발급 요청을 처리했습니다. key={}, status={}", rtKey(userId, sid), rotation.status());
        return rotation;
    }

    @Override
    public void delete(Long userId, String sid) {
        Long deletedCount = stringRedisTemplate.delete(List.of(rtKey(userId, sid), graceKey(userId, sid)));
        log.info("RefreshToken이 삭제되었습니다. key={}, count={}", rtKey(userId, sid), deletedCount);
    }

    @Override
    public void deleteAllByUserId(Long userId) {
        Set<String> keys = stringRedisTemplate.keys(SESSION_KEY_PREFIX + userId + ":*");
        if (keys == null || keys.isEmpty()) {
            return;
        }
        List<String> keysWithGrace = new ArrayList<>(keys);
        keys.forEach(key -> keysWithGrace.add(GRACE_KEY_PREFIX + key.substring(SESSION_KEY_PREFIX.length())));
        stringRedisTemplate.delete(keysWithGrace);
        log.info("사용자의 모든 RefreshToken이 삭제되었습니다. userId={}, count={}", userId, keys.size());
    }

    private String rtKey(Long userId, String sid) {
        return SESSION_KEY_PREFIX + userId + ":" + sid;
    }

    private String graceKey(Long userId, String sid) {
        return GRACE_KEY_PREFIX + userId + ":" + sid;
    }

    private RefreshTokenRotation toRotation(Object reply) {
        if (!(reply instanceof List<?> values) || values.isEmpty()) {
            throw new BusinessException(ErrorCode.INTERNAL_SERVER_ERROR);
        }
        RefreshTokenRotation.Status status = RefreshTokenRotation.Status.valueOf(values.getFirst().toString());
        if (values.size() == 1) {
            return new RefreshTokenRotation(status, null, null);
        }
        return new RefreshTokenRotation(
            status,
            values.get(1).toString(),
            Instant.ofEpochSecond(Long.parseLong(values.get(2).toString()))
        );
    }

    private String hash(String raw) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] bytes = digest.digest(raw.getBytes(StandardCharsets.UTF_8));
            return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
        } catch (NoSuchAlgorithmException e) {
            throw new BusinessException(ErrorCode.INTERNAL_SERVER_ERROR, e);
        }
    }
}
