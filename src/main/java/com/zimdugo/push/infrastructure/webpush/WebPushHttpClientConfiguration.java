package com.zimdugo.push.infrastructure.webpush;

import com.zimdugo.push.config.PushReminderDispatchProperties;
import org.apache.http.HttpResponse;
import org.apache.http.client.config.RequestConfig;
import org.apache.http.impl.client.DefaultConnectionKeepAliveStrategy;
import org.apache.http.impl.nio.client.CloseableHttpAsyncClient;
import org.apache.http.impl.nio.client.HttpAsyncClients;
import org.apache.http.protocol.HttpContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
public class WebPushHttpClientConfiguration {

    private static final long MAXIMUM_IDLE_MILLIS = 30_000L;

    @Bean(destroyMethod = "close")
    public CloseableHttpAsyncClient webPushHttpClient(PushReminderDispatchProperties properties) {
        // 연결 풀 기본값(호스트별 2개)이 동시 발송을 막지 않도록 상한을 동시 발송 수와 맞춘다.
        int maximumConnections = properties.getMaximumConcurrentDeliveries();
        CloseableHttpAsyncClient client = HttpAsyncClients.custom()
            .setMaxConnTotal(maximumConnections)
            .setMaxConnPerRoute(maximumConnections)
            .setKeepAliveStrategy(this::keepAliveMillis)
            .setDefaultRequestConfig(RequestConfig.custom()
                .setConnectTimeout(Math.toIntExact(properties.getDeliveryTimeoutMillis()))
                // 검증한 푸시 서비스 주소 밖으로 요청이 나가지 않도록 리다이렉트를 따라가지 않는다.
                .setRedirectsEnabled(false)
                .build())
            // 클라이언트를 공유하므로 한 구독의 응답 쿠키가 다른 구독의 요청에 실리지 않게 한다.
            .disableCookieManagement()
            .build();
        client.start();
        return client;
    }

    /**
     * 오래 쉰 연결은 중간 장비가 알리지 않고 끊었을 수 있으므로 다시 쓰지 않는다.
     */
    private long keepAliveMillis(HttpResponse response, HttpContext context) {
        long serverHint = DefaultConnectionKeepAliveStrategy.INSTANCE.getKeepAliveDuration(response, context);
        return serverHint > 0 ? Math.min(serverHint, MAXIMUM_IDLE_MILLIS) : MAXIMUM_IDLE_MILLIS;
    }
}
