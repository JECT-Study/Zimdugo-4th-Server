package com.zimdugo.user.infrastructure.visitor;

import com.zimdugo.user.domain.VisitorAccessEvent;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.security.Principal;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Arrays;
import java.util.UUID;
import java.util.concurrent.Executor;
import java.util.regex.Pattern;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseCookie;
import org.springframework.web.servlet.HandlerInterceptor;

@Slf4j
@RequiredArgsConstructor
public class VisitorInterceptor implements HandlerInterceptor {

    private static final String VISITOR_COOKIE_NAME = "visitorId";
    private static final Duration COOKIE_MAX_AGE = Duration.ofDays(365);
    private static final Duration VISIT_CACHE_TTL = Duration.ofDays(1);
    /** Redis 장애 중 밀린 기록이 쌓이지 않도록, 실패하면 이 시간 동안 Redis를 호출하지 않는다. */
    private static final Duration FAILURE_BACKOFF = Duration.ofSeconds(10);
    /** 검색 로봇, 링크 미리보기, 화면 서버처럼 사람이 아닌 요청. 휴대폰 이름인 CUBOT은 봇이 아니다. */
    private static final Pattern BOT_USER_AGENT = Pattern.compile(
        "(?<!cu)bot\\b|crawler|spider|slurp|yeti/|daum/|-user/|facebookexternalhit|headlesschrome"
            + "|google-inspectiontool|googleother|chrome-lighthouse"
            + "|^(?:axios|node|curl|python)",
        Pattern.CASE_INSENSITIVE
    );

    private final ApplicationEventPublisher eventPublisher;
    private final StringRedisTemplate stringRedisTemplate;
    private final Executor recordingExecutor;
    private final Clock clock;
    private final boolean secureCookie;
    private volatile Instant skipRecordingUntil = Instant.MIN;

    @Override
    public boolean preHandle(
        HttpServletRequest request,
        HttpServletResponse response,
        Object handler
    ) {
        String visitorId = findVisitorId(request);
        if (visitorId == null) {
            // 쿠키를 돌려보내지 않는 요청이 매번 새 방문자로 세이지 않도록 발급만 하고, 쿠키를 가지고 오면 센다.
            addVisitorCookie(response, UUID.randomUUID().toString());
            return true;
        }
        if (isBot(request)) {
            return true;
        }

        Long userId = extractUserId(request);
        LocalDateTime now = LocalDateTime.now(clock);

        // Redis 응답이 늦어도 요청이 기다리지 않도록 기록은 다른 스레드에서 한다.
        recordingExecutor.execute(() -> recordVisit(visitorId, userId, now));
        return true;
    }

    private void recordVisit(String visitorId, Long userId, LocalDateTime now) {
        if (clock.instant().isBefore(skipRecordingUntil)) {
            return;
        }

        LocalDate date = now.toLocalDate();
        String redisKey = "visitor:" + date.format(DateTimeFormatter.BASIC_ISO_DATE) + ":" + visitorId;
        try {
            Boolean firstVisit = stringRedisTemplate.opsForValue()
                .setIfAbsent(redisKey, "visited", VISIT_CACHE_TTL);
            if (Boolean.TRUE.equals(firstVisit)) {
                eventPublisher.publishEvent(new VisitorAccessEvent(
                    visitorId,
                    userId,
                    date,
                    now
                ));
            }
        } catch (RuntimeException exception) {
            skipRecordingUntil = clock.instant().plus(FAILURE_BACKOFF);
            log.warn("방문자 통계 수집 실패로 {}초 동안 기록 생략", FAILURE_BACKOFF.toSeconds(), exception);
        }
    }

    private String findVisitorId(HttpServletRequest request) {
        Cookie[] cookies = request.getCookies();
        if (cookies == null) {
            return null;
        }

        return Arrays.stream(cookies)
            .filter(cookie -> VISITOR_COOKIE_NAME.equals(cookie.getName()))
            .map(Cookie::getValue)
            .findFirst()
            .filter(this::isValidVisitorId)
            .orElse(null);
    }

    private boolean isBot(HttpServletRequest request) {
        String userAgent = request.getHeader(HttpHeaders.USER_AGENT);
        return userAgent != null && BOT_USER_AGENT.matcher(userAgent).find();
    }

    private boolean isValidVisitorId(String visitorId) {
        if (visitorId == null || visitorId.isBlank()) {
            return false;
        }

        try {
            return UUID.fromString(visitorId).toString().equalsIgnoreCase(visitorId);
        } catch (IllegalArgumentException exception) {
            return false;
        }
    }

    private void addVisitorCookie(HttpServletResponse response, String visitorId) {
        ResponseCookie cookie = ResponseCookie.from(VISITOR_COOKIE_NAME, visitorId)
            .httpOnly(true)
            .secure(secureCookie)
            .sameSite("Lax")
            .path("/")
            .maxAge(COOKIE_MAX_AGE)
            .build();
        response.addHeader(HttpHeaders.SET_COOKIE, cookie.toString());
    }

    private Long extractUserId(HttpServletRequest request) {
        Principal principal = request.getUserPrincipal();
        if (principal == null || principal.getName() == null || principal.getName().isBlank()) {
            return null;
        }

        try {
            return Long.valueOf(principal.getName());
        } catch (NumberFormatException exception) {
            return null;
        }
    }
}
