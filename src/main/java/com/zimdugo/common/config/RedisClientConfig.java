package com.zimdugo.common.config;

import io.lettuce.core.resource.Delay;
import java.time.Duration;
import java.util.concurrent.TimeUnit;
import org.springframework.boot.data.redis.autoconfigure.ClientResourcesBuilderCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Lettuce는 재연결 간격을 1ms부터 두 배씩 최대 30초까지 늘린다. 이 간격이 명령 대기 시간보다 길면
 * Redis가 돌아온 뒤에도 로그인과 토큰 재발급이 계속 실패하므로, 간격을 1초로 제한한다.
 */
@Configuration
public class RedisClientConfig {

    private static final Duration MAX_RECONNECT_DELAY = Duration.ofSeconds(1);
    private static final int BACKOFF_BASE = 2;

    @Bean
    public ClientResourcesBuilderCustomizer redisReconnectDelayCustomizer() {
        return builder -> builder.reconnectDelay(
            Delay.exponential(Duration.ZERO, MAX_RECONNECT_DELAY, BACKOFF_BASE, TimeUnit.MILLISECONDS)
        );
    }
}
