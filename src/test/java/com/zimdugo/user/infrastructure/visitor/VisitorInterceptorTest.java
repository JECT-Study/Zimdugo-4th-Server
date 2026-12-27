package com.zimdugo.user.infrastructure.visitor;

import com.zimdugo.user.domain.VisitorAccessEvent;
import jakarta.servlet.http.Cookie;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.InstantSource;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.http.HttpHeaders;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class VisitorInterceptorTest {

    private static final String VISITOR_ID = "7d444840-9dc0-11d1-b245-5ffdce74fad2";
    private static final Clock CLOCK = Clock.fixed(
        Instant.parse("2026-06-22T03:00:00Z"),
        ZoneId.of("Asia/Seoul")
    );

    private ApplicationEventPublisher eventPublisher;
    private StringRedisTemplate redisTemplate;
    private ValueOperations<String, String> valueOperations;
    private MockHttpServletRequest request;
    private MockHttpServletResponse response;
    private VisitorInterceptor interceptor;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        eventPublisher = mock(ApplicationEventPublisher.class);
        redisTemplate = mock(StringRedisTemplate.class);
        valueOperations = mock(ValueOperations.class);
        request = new MockHttpServletRequest();
        response = new MockHttpServletResponse();
        when(redisTemplate.opsForValue()).thenReturn(valueOperations);
        interceptor = new VisitorInterceptor(eventPublisher, redisTemplate, Runnable::run, CLOCK, true);
    }

    @Test
    void publishesOnlyWhenRedisClaimsFirstVisit() {
        request.setCookies(new Cookie("visitorId", VISITOR_ID));
        when(valueOperations.setIfAbsent(
            "visitor:20260622:" + VISITOR_ID,
            "visited",
            Duration.ofDays(1)
        )).thenReturn(true);

        assertThat(interceptor.preHandle(request, response, new Object())).isTrue();

        verify(eventPublisher).publishEvent(any(VisitorAccessEvent.class));
    }

    @Test
    void skipsEventWhenVisitWasAlreadyClaimed() {
        request.setCookies(new Cookie("visitorId", VISITOR_ID));
        when(valueOperations.setIfAbsent(anyString(), eq("visited"), eq(Duration.ofDays(1))))
            .thenReturn(false);

        assertThat(interceptor.preHandle(request, response, new Object())).isTrue();

        verifyNoInteractions(eventPublisher);
    }

    @Test
    void allowsRequestAndSkipsEventWhenRedisFails() {
        request.setCookies(new Cookie("visitorId", VISITOR_ID));
        when(valueOperations.setIfAbsent(anyString(), eq("visited"), eq(Duration.ofDays(1))))
            .thenThrow(new RedisConnectionFailureException("unavailable"));

        assertThat(interceptor.preHandle(request, response, new Object())).isTrue();

        verifyNoInteractions(eventPublisher);
    }

    @Test
    void skipsRedisForTenSecondsAfterFailureThenRetries() {
        request.setCookies(new Cookie("visitorId", VISITOR_ID));
        AtomicReference<Instant> now = new AtomicReference<>(CLOCK.instant());
        InstantSource source = now::get;
        interceptor = new VisitorInterceptor(
            eventPublisher, redisTemplate, Runnable::run, source.withZone(CLOCK.getZone()), true);
        when(valueOperations.setIfAbsent(anyString(), eq("visited"), eq(Duration.ofDays(1))))
            .thenThrow(new RedisConnectionFailureException("unavailable"))
            .thenReturn(true);

        interceptor.preHandle(request, response, new Object());
        now.updateAndGet(instant -> instant.plusMillis(9_999));
        interceptor.preHandle(request, response, new Object());
        verify(valueOperations, times(1)).setIfAbsent(anyString(), anyString(), any(Duration.class));

        now.updateAndGet(instant -> instant.plusMillis(1));
        interceptor.preHandle(request, response, new Object());
        verify(valueOperations, times(2)).setIfAbsent(anyString(), anyString(), any(Duration.class));
        verify(eventPublisher).publishEvent(any(VisitorAccessEvent.class));
    }

    @Test
    void recordsVisitOnExecutorWithoutTouchingRedisOnRequestThread() {
        List<Runnable> tasks = new ArrayList<>();
        interceptor = new VisitorInterceptor(eventPublisher, redisTemplate, tasks::add, CLOCK, true);
        request.setCookies(new Cookie("visitorId", VISITOR_ID));
        request.setUserPrincipal(() -> "42");
        when(valueOperations.setIfAbsent(anyString(), eq("visited"), eq(Duration.ofDays(1)))).thenReturn(true);

        assertThat(interceptor.preHandle(request, response, new Object())).isTrue();
        verifyNoInteractions(redisTemplate, eventPublisher);

        request.setUserPrincipal(null);
        tasks.getFirst().run();
        ArgumentCaptor<VisitorAccessEvent> event = ArgumentCaptor.forClass(VisitorAccessEvent.class);
        verify(eventPublisher).publishEvent(event.capture());
        assertThat(event.getValue().userId()).isEqualTo(42L);
    }

    @Test
    void countsVisitorOncePerDayOnlyAfterIssuedCookieComesBack() {
        claimVisitsInMemory();

        interceptor.preHandle(request, response, new Object());
        Cookie issued = response.getCookie("visitorId");
        assertThat(issued).isNotNull();
        verifyNoInteractions(eventPublisher);

        request.setCookies(issued);
        MockHttpServletResponse nextResponse = new MockHttpServletResponse();
        interceptor.preHandle(request, nextResponse, new Object());
        ArgumentCaptor<VisitorAccessEvent> event = ArgumentCaptor.forClass(VisitorAccessEvent.class);
        verify(eventPublisher).publishEvent(event.capture());
        assertThat(event.getValue().visitorIdentifier()).isEqualTo(issued.getValue());
        assertThat(nextResponse.getHeader(HttpHeaders.SET_COOKIE)).isNull();

        interceptor.preHandle(request, new MockHttpServletResponse(), new Object());
        verify(eventPublisher, times(1)).publishEvent(any(VisitorAccessEvent.class));
    }

    @Test
    void neverCountsRequestsWithoutCookie() {
        claimVisitsInMemory();

        for (int i = 0; i < 5; i++) {
            MockHttpServletResponse eachResponse = new MockHttpServletResponse();
            interceptor.preHandle(new MockHttpServletRequest(), eachResponse, new Object());
            assertThat(eachResponse.getCookie("visitorId")).isNotNull();
        }

        verifyNoInteractions(redisTemplate, eventPublisher);
    }

    @Test
    void replacesInvalidCookieWithHardenedCookieWithoutCounting() {
        request.setCookies(new Cookie("visitorId", "not-a-uuid"));

        interceptor.preHandle(request, response, new Object());

        verifyNoInteractions(redisTemplate, eventPublisher);
        assertThat(response.getHeader(HttpHeaders.SET_COOKIE))
            .contains("visitorId=")
            .contains("Path=/")
            .contains("Max-Age=31536000")
            .contains("Secure")
            .contains("HttpOnly")
            .contains("SameSite=Lax")
            .doesNotContain("not-a-uuid");
    }

    private void claimVisitsInMemory() {
        Set<String> claimed = new HashSet<>();
        when(valueOperations.setIfAbsent(anyString(), eq("visited"), eq(Duration.ofDays(1))))
            .thenAnswer(invocation -> claimed.add(invocation.getArgument(0)));
    }
}
