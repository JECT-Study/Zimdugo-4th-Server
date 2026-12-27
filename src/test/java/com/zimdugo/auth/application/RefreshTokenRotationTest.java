package com.zimdugo.auth.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.BDDMockito.given;

import com.zimdugo.auth.infrastructure.persistence.RedisRefreshTokenRepository;
import com.zimdugo.core.exception.BusinessException;
import com.zimdugo.core.exception.ErrorCode;
import com.zimdugo.user.application.UserQueryService;
import com.zimdugo.user.domain.User;
import com.zimdugo.user.domain.UserRole;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.data.redis.test.autoconfigure.DataRedisTest;
import org.springframework.context.annotation.Import;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

@DataRedisTest
@Testcontainers(disabledWithoutDocker = true)
@EnableConfigurationProperties(JwtProperties.class)
@Import({
    AuthCommandService.class,
    OAuth2LoginSessionService.class,
    AccessTokenValidationService.class,
    JwtTokenProvider.class,
    RedisRefreshTokenRepository.class
})
class RefreshTokenRotationTest {

    private static final long USER_ID = 1L;
    private static final String EMAIL = "test@zimdugo.com";

    @Container
    static GenericContainer<?> redis =
        new GenericContainer<>("redis:7-alpine").withExposedPorts(6379);

    @DynamicPropertySource
    static void redisProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.data.redis.host", redis::getHost);
        registry.add("spring.data.redis.port", () -> redis.getMappedPort(6379));
    }

    @Autowired
    private AuthCommandService authCommandService;

    @Autowired
    private OAuth2LoginSessionService loginSessionService;

    @Autowired
    private AccessTokenValidationService accessTokenValidationService;

    @Autowired
    private JwtTokenProvider jwtTokenProvider;

    @Autowired
    private StringRedisTemplate redisTemplate;

    @MockitoBean
    private UserQueryService userQueryService;

    @BeforeEach
    void setUp() {
        redisTemplate.getConnectionFactory().getConnection().serverCommands().flushAll();
        User user = Mockito.mock(User.class);
        given(user.getId()).willReturn(USER_ID);
        given(user.getEmail()).willReturn(EMAIL);
        given(user.getRoleOrDefault()).willReturn(UserRole.USER);
        given(userQueryService.findById(USER_ID)).willReturn(user);
    }

    @Test
    @DisplayName("같은 토큰으로 2건이 동시에 재발급해도 후속 토큰은 하나다")
    void twoConcurrentRefreshes_shareOneSuccessor() throws Exception {
        assertThat(countRoundsWithoutSingleSuccessor(200, 2)).isZero();
    }

    @Test
    @DisplayName("같은 토큰으로 8건이 동시에 재발급해도 후속 토큰은 하나다")
    void eightConcurrentRefreshes_shareOneSuccessor() throws Exception {
        assertThat(countRoundsWithoutSingleSuccessor(50, 8)).isZero();
    }

    @Test
    @DisplayName("응답을 받지 못하고 새로고침해 옛 토큰을 다시 보내면 처음과 같은 후속 토큰을 받는다")
    void lostResponse_returnsSameSuccessor() {
        OAuth2LoginSessionResult session = login();
        String successor = refresh(session.refreshToken());

        assertThat(refresh(session.refreshToken())).isEqualTo(successor);

        endGrace(session.sid());
        assertThat(refresh(successor)).isNotEqualTo(successor);
    }

    @Test
    @DisplayName("앞선 응답이 늦게 도착해 쿠키를 덮어써도 세션이 유지된다")
    void reorderedResponses_keepSession() {
        OAuth2LoginSessionResult session = login();
        String delayedResponse = refresh(session.refreshToken());
        String otherTab = refresh(session.refreshToken());
        refresh(otherTab);

        // 늦게 도착한 첫 응답이 쿠키에 남은 채 유예가 끝난 뒤 다음 재발급이 온다.
        endGrace(session.sid());

        assertThat(refresh(delayedResponse)).isNotBlank();
    }

    @Test
    @DisplayName("유예가 지난 뒤 이미 쓴 토큰이 오면 세션을 폐기하고 최신 토큰도 거절한다")
    void reuseAfterGrace_revokesSession() {
        OAuth2LoginSessionResult session = login();
        String latest = refresh(session.refreshToken());
        endGrace(session.sid());

        assertRejected(session.refreshToken(), ErrorCode.REFRESH_TOKEN_REVOKED);
        assertRejected(latest, ErrorCode.REFRESH_TOKEN_MISMATCH);
    }

    @Test
    @DisplayName("유예 안이라도 직전보다 오래된 토큰이 오면 세션을 폐기한다")
    void olderThanPreviousToken_revokesSession() {
        OAuth2LoginSessionResult session = login();
        String second = refresh(session.refreshToken());
        endGrace(session.sid());
        String third = refresh(second);

        assertRejected(session.refreshToken(), ErrorCode.REFRESH_TOKEN_REVOKED);
        assertRejected(third, ErrorCode.REFRESH_TOKEN_MISMATCH);
    }

    @Test
    @DisplayName("재사용으로 폐기해도 같은 사용자의 다른 세션은 유지한다")
    void reuse_keepsOtherSessions() {
        OAuth2LoginSessionResult stolen = login();
        OAuth2LoginSessionResult other = login();
        refresh(stolen.refreshToken());
        endGrace(stolen.sid());
        assertRejected(stolen.refreshToken(), ErrorCode.REFRESH_TOKEN_REVOKED);

        assertThat(refresh(other.refreshToken())).isNotBlank();
    }

    @Test
    @DisplayName("이전 배포가 저장한 값으로 재발급하고, 이전 배포가 읽을 수 있는 값과 30일 TTL을 남긴다")
    void storedValue_isCompatibleWithPreviousRelease() throws Exception {
        OAuth2LoginSessionResult session = login();
        redisTemplate.opsForValue().set(
            sessionKey(session.sid()), sha256(session.refreshToken()), Duration.ofDays(1));

        String successor = refresh(session.refreshToken());

        assertThat(redisTemplate.opsForValue().get(sessionKey(session.sid()))).isEqualTo(sha256(successor));
        assertThat(redisTemplate.getExpire(sessionKey(session.sid())))
            .isBetween(Duration.ofDays(30).minusMinutes(1).toSeconds(), Duration.ofDays(30).toSeconds());
    }

    @Test
    @DisplayName("롤백된 이전 배포가 교체한 뒤 다시 배포해도 최신 토큰으로 재발급한다")
    void rotationByPreviousRelease_isRespected() throws Exception {
        OAuth2LoginSessionResult session = login();
        refresh(session.refreshToken());
        String rotatedByPreviousRelease =
            jwtTokenProvider.generateTokens(USER_ID, EMAIL, "USER", session.sid()).refreshToken();
        redisTemplate.opsForValue().set(
            sessionKey(session.sid()), sha256(rotatedByPreviousRelease), Duration.ofDays(30));

        String successor = refresh(rotatedByPreviousRelease);

        assertThat(successor).isNotEqualTo(rotatedByPreviousRelease);
        assertThat(redisTemplate.opsForValue().get(sessionKey(session.sid()))).isEqualTo(sha256(successor));
    }

    @Test
    @DisplayName("로그아웃한 세션은 유예 안의 토큰으로도 되살아나지 않는다")
    void logout_removesSessionWithinGrace() {
        OAuth2LoginSessionResult session = login();
        String successor = refresh(session.refreshToken());

        authCommandService.logout(successor, null);

        assertRejected(session.refreshToken(), ErrorCode.REFRESH_TOKEN_MISMATCH);
        assertRejected(successor, ErrorCode.REFRESH_TOKEN_MISMATCH);
        assertThat(redisTemplate.keys("*")).isEmpty();
    }

    @Test
    @DisplayName("로그아웃과 재발급이 겹쳐도 지운 세션이 되살아나지 않는다")
    void logoutDuringRefresh_neverRestoresSession() throws Exception {
        int revived = 0;
        try (ExecutorService executor = Executors.newFixedThreadPool(2)) {
            for (int round = 0; round < 200; round++) {
                OAuth2LoginSessionResult session = login();
                CyclicBarrier barrier = new CyclicBarrier(2);
                Future<String> refresh = executor.submit(refreshAt(barrier, session.refreshToken()));
                Future<?> logout = executor.submit(() -> {
                    barrier.await();
                    authCommandService.logout(session.refreshToken(), null);
                    return null;
                });
                refresh.get();
                logout.get();
                if (Boolean.TRUE.equals(redisTemplate.hasKey(sessionKey(session.sid())))) {
                    revived++;
                }
            }
        }
        assertThat(revived).isZero();
    }

    @Test
    @DisplayName("사용자 조회가 실패하면 토큰을 교체하지 않는다")
    void userLookupFailure_doesNotRotate() throws Exception {
        OAuth2LoginSessionResult session = login();
        User user = userQueryService.findById(USER_ID);
        given(userQueryService.findById(USER_ID))
            .willThrow(new IllegalStateException("DB 연결 실패"))
            .willReturn(user);

        assertThatThrownBy(() -> refresh(session.refreshToken())).isInstanceOf(IllegalStateException.class);

        assertThat(redisTemplate.opsForValue().get(sessionKey(session.sid())))
            .isEqualTo(sha256(session.refreshToken()));
        assertThat(refresh(session.refreshToken())).isNotBlank();
    }

    @Test
    @DisplayName("access token으로는 재발급할 수 없고 refresh token은 인증을 통과하지 못한다")
    void tokenTypes_areNotInterchangeable() {
        OAuth2LoginSessionResult session = login();
        AuthRefreshResult result = authCommandService.refresh(session.refreshToken());

        assertRejected(result.accessToken(), ErrorCode.INVALID_REFRESH_TOKEN);
        assertThat(accessTokenValidationService.isValidForAuthentication(result.accessToken())).isTrue();
        assertThat(accessTokenValidationService.isValidForAuthentication(result.refreshToken())).isFalse();
    }

    @Test
    @DisplayName("로그아웃은 종류가 맞는 토큰만 받는다")
    void logout_ignoresTokensOfWrongType() {
        OAuth2LoginSessionResult session = login();
        AuthRefreshResult result = authCommandService.refresh(session.refreshToken());

        authCommandService.logout(result.accessToken(), result.refreshToken());
        assertThat(redisTemplate.hasKey(sessionKey(session.sid()))).isTrue();

        authCommandService.logout(null, result.accessToken());
        assertThat(redisTemplate.hasKey(sessionKey(session.sid()))).isFalse();
    }

    private int countRoundsWithoutSingleSuccessor(int rounds, int requests) throws Exception {
        int failedRounds = 0;
        try (ExecutorService executor = Executors.newFixedThreadPool(requests)) {
            for (int round = 0; round < rounds; round++) {
                OAuth2LoginSessionResult session = login();
                CyclicBarrier barrier = new CyclicBarrier(requests);
                List<Future<String>> futures = new ArrayList<>();
                for (int i = 0; i < requests; i++) {
                    futures.add(executor.submit(refreshAt(barrier, session.refreshToken())));
                }
                Set<String> successors = new HashSet<>();
                for (Future<String> future : futures) {
                    successors.add(future.get());
                }
                String stored = redisTemplate.opsForValue().get(sessionKey(session.sid()));
                if (successors.size() != 1 || !stored.equals(sha256(successors.iterator().next()))) {
                    failedRounds++;
                }
            }
        }
        return failedRounds;
    }

    private Callable<String> refreshAt(CyclicBarrier barrier, String refreshToken) {
        return () -> {
            barrier.await();
            try {
                return refresh(refreshToken);
            } catch (BusinessException e) {
                return e.getErrorCode().getCode();
            }
        };
    }

    private OAuth2LoginSessionResult login() {
        return loginSessionService.createSession(USER_ID, EMAIL, "USER");
    }

    private String refresh(String refreshToken) {
        return authCommandService.refresh(refreshToken).refreshToken();
    }

    private void assertRejected(String refreshToken, ErrorCode errorCode) {
        assertThatThrownBy(() -> refresh(refreshToken))
            .isInstanceOfSatisfying(BusinessException.class,
                e -> assertThat(e.getErrorCode()).isEqualTo(errorCode));
    }

    /** 유예 키의 만료를 기다리지 않고 만료된 상태를 만든다. */
    private void endGrace(String sid) {
        redisTemplate.delete("auth:rt-grace:" + USER_ID + ":" + sid);
    }

    private String sessionKey(String sid) {
        return "auth:rt:" + USER_ID + ":" + sid;
    }

    private String sha256(String raw) throws Exception {
        byte[] digest = MessageDigest.getInstance("SHA-256").digest(raw.getBytes(StandardCharsets.UTF_8));
        return Base64.getUrlEncoder().withoutPadding().encodeToString(digest);
    }
}
