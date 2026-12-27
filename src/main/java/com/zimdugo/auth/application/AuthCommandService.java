package com.zimdugo.auth.application;

import com.zimdugo.auth.domain.IssuedRefreshToken;
import com.zimdugo.auth.domain.RefreshTokenRepository;
import com.zimdugo.auth.domain.RefreshTokenRotation;
import com.zimdugo.core.exception.BusinessException;
import com.zimdugo.core.exception.ErrorCode;
import com.zimdugo.user.application.UserQueryService;
import com.zimdugo.user.domain.User;
import java.time.Duration;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Slf4j
@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class AuthCommandService {

    private final JwtTokenProvider jwtTokenProvider;
    private final JwtProperties jwtProperties;
    private final UserQueryService userQueryService;
    private final RefreshTokenRepository refreshTokenRepository;

    // Redis 응답을 기다리는 동안 DB 커넥션을 쥐지 않도록 트랜잭션 없이 실행한다. 사용자 조회는 자체 트랜잭션을 쓴다.
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public AuthRefreshResult refresh(String refreshToken) {
        validateRefreshToken(refreshToken);

        Long userId = jwtTokenProvider.getUserId(refreshToken);
        String sid = jwtTokenProvider.getSid(refreshToken);

        // 조회가 실패했을 때 토큰만 교체되지 않도록 사용자를 먼저 찾는다.
        User user = userQueryService.findById(userId);
        String currentRefreshToken = rotateRefreshToken(userId, sid, refreshToken);

        return new AuthRefreshResult(
            user.getId(),
            user.getEmail(),
            jwtTokenProvider.generateAccessToken(
                user.getId(),
                user.getEmail(),
                user.getRoleOrDefault().name(),
                sid
            ),
            currentRefreshToken
        );
    }

    @Transactional
    public void logout(String refreshToken, String accessToken) {
        LogoutTarget logoutTarget = extractLogoutTarget(refreshToken, accessToken);
        if (logoutTarget != null) {
            refreshTokenRepository.delete(logoutTarget.userId(), logoutTarget.sid());
        }
    }

    private void validateRefreshToken(String refreshToken) {
        if (refreshToken == null || refreshToken.isBlank()) {
            throw new BusinessException(ErrorCode.REFRESH_TOKEN_NOT_FOUND);
        }

        if (!jwtTokenProvider.isValidRefreshToken(refreshToken)) {
            throw new BusinessException(ErrorCode.INVALID_REFRESH_TOKEN);
        }
    }

    private String rotateRefreshToken(Long userId, String sid, String refreshToken) {
        IssuedRefreshToken nextToken = jwtTokenProvider.generateRefreshToken(userId, sid);
        RefreshTokenRotation rotation = refreshTokenRepository.rotate(
            userId,
            sid,
            refreshToken,
            nextToken,
            Duration.ofSeconds(jwtProperties.refreshTokenGraceSeconds())
        );

        return switch (rotation.status()) {
            case ROTATED -> nextToken.value();
            case WITHIN_GRACE -> jwtTokenProvider.signRefreshToken(userId, sid, rotation.jti(), rotation.issuedAt());
            case REUSED -> {
                log.warn("이미 사용한 RefreshToken이 다시 사용되어 세션을 폐기했습니다. userId={}, sid={}", userId, sid);
                throw new BusinessException(ErrorCode.REFRESH_TOKEN_REVOKED);
            }
            case NOT_FOUND -> throw new BusinessException(ErrorCode.REFRESH_TOKEN_MISMATCH);
        };
    }

    private LogoutTarget extractLogoutTarget(String refreshToken, String accessToken) {
        if (refreshToken != null && !refreshToken.isBlank() && jwtTokenProvider.isValidRefreshToken(refreshToken)) {
            return new LogoutTarget(
                jwtTokenProvider.getUserId(refreshToken),
                jwtTokenProvider.getSid(refreshToken)
            );
        }

        if (accessToken != null && !accessToken.isBlank() && jwtTokenProvider.isValidAccessToken(accessToken)) {
            return new LogoutTarget(
                jwtTokenProvider.getUserId(accessToken),
                jwtTokenProvider.getSid(accessToken)
            );
        }

        return null;
    }

    private record LogoutTarget(Long userId, String sid) {
    }
}
