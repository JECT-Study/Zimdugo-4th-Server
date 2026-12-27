package com.zimdugo.push.infrastructure.webpush;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.mock;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.zimdugo.push.config.PushReminderDispatchProperties;
import com.zimdugo.push.domain.PushLocale;
import com.zimdugo.push.domain.PushNotificationType;
import com.zimdugo.push.domain.PushSubscription;
import com.zimdugo.push.domain.WebPushSendResult;
import java.security.Security;
import java.util.concurrent.TimeoutException;
import nl.martijndwars.webpush.Encoding;
import nl.martijndwars.webpush.Notification;
import nl.martijndwars.webpush.PushService;
import org.apache.http.client.methods.HttpPost;
import org.bouncycastle.jce.provider.BouncyCastleProvider;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class WebPushJavaSenderTest {

    private static final String USER_PUBLIC_KEY =
        "BGgL7I82SAQM78oyGwaJdrQFhVfZqL9h4Y18BLtgJQ-9pSGXwxqAWQudqmcv41RcWgk1ssUeItv4-8khxbhYveM";
    private static final String USER_AUTH = "AAAAAAAAAAAAAAAAAAAAAA";
    private static final HttpPost REQUEST = new HttpPost("https://fcm.googleapis.com/fcm/send/example");

    private final WebPushServiceFactory webPushServiceFactory = mock(WebPushServiceFactory.class);
    private final PushService pushService = mock(PushService.class);
    private final WebPushHttpClient httpClient = mock(WebPushHttpClient.class);
    private WebPushJavaSender sender;

    @BeforeAll
    static void registerProvider() {
        if (Security.getProvider("BC") == null) {
            Security.addProvider(new BouncyCastleProvider());
        }
    }

    @BeforeEach
    void setUp() throws Exception {
        PushReminderDispatchProperties properties = new PushReminderDispatchProperties();
        properties.setDeliveryTtlSeconds(60);
        sender = new WebPushJavaSender(webPushServiceFactory, httpClient, new ObjectMapper(), properties);
        given(webPushServiceFactory.create()).willReturn(pushService);
        given(pushService.preparePost(any(Notification.class), eq(Encoding.AES128GCM))).willReturn(REQUEST);
    }

    @Test
    @DisplayName("푸시 서비스가 제한 시간 안에 응답하지 않으면 재시도 대상으로 반환한다")
    void returnsRetryableWhenTimedOut() throws Exception {
        given(httpClient.execute(REQUEST)).willThrow(new TimeoutException());

        assertThat(send()).isEqualTo(WebPushSendResult.RETRYABLE_FAILURE);
    }

    @Test
    @DisplayName("응답 대기 중 인터럽트되면 재시도 대상으로 반환하고 인터럽트 상태를 유지한다")
    void keepsInterruptedStatus() throws Exception {
        given(httpClient.execute(REQUEST)).willThrow(new InterruptedException());

        WebPushSendResult result = send();
        boolean interrupted = Thread.interrupted();

        assertThat(result).isEqualTo(WebPushSendResult.RETRYABLE_FAILURE);
        assertThat(interrupted).isTrue();
    }

    @Test
    @DisplayName("푸시 서비스가 2xx로 응답하면 발송 성공으로 반환한다")
    void returnsSentForSuccessfulResponse() throws Exception {
        given(httpClient.execute(REQUEST)).willReturn(201);

        assertThat(send()).isEqualTo(WebPushSendResult.SENT);
    }

    @Test
    @DisplayName("구독이 만료됐다는 410 응답은 구독 만료로 반환한다")
    void returnsExpiredForGoneResponse() throws Exception {
        given(httpClient.execute(REQUEST)).willReturn(410);

        assertThat(send()).isEqualTo(WebPushSendResult.SUBSCRIPTION_EXPIRED);
    }

    @Test
    @DisplayName("푸시 서비스의 5xx 응답은 재시도 대상으로 반환한다")
    void returnsRetryableForServerError() throws Exception {
        given(httpClient.execute(REQUEST)).willReturn(503);

        assertThat(send()).isEqualTo(WebPushSendResult.RETRYABLE_FAILURE);
    }

    @Test
    @DisplayName("기동 직후 BouncyCastle이 등록되지 않은 상태에서도 첫 발송이 성공한다")
    void sendsWhenProviderIsRegisteredByPushServiceCreation() throws Exception {
        Security.removeProvider("BC");
        given(webPushServiceFactory.create()).willAnswer(invocation -> {
            registerProvider();
            return pushService;
        });
        given(httpClient.execute(REQUEST)).willReturn(201);

        try {
            assertThat(send()).isEqualTo(WebPushSendResult.SENT);
        } finally {
            registerProvider();
        }
    }

    private WebPushSendResult send() {
        PushSubscription subscription = new PushSubscription(
            "https://fcm.googleapis.com/fcm/send/example", USER_PUBLIC_KEY, USER_AUTH, PushLocale.KO
        );
        return sender.send(subscription, PushNotificationType.END, 1L, "서울역 물품보관함");
    }
}
