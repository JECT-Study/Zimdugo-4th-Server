package com.zimdugo.push.config;

import jakarta.validation.constraints.Min;
import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

@Getter
@Setter
@Validated
@ConfigurationProperties(prefix = "push.reminder")
public class PushReminderDispatchProperties {

    private static final long DEFAULT_DELIVERY_TIMEOUT_MILLIS = 5_000L;
    private static final int DEFAULT_MAXIMUM_CONCURRENT_DELIVERIES = 20;

    @Min(1)
    private int deliveryTtlSeconds;

    @Min(1)
    private int deliveryRetryDelaySeconds;

    @Min(1)
    private int maximumDeliveryAttempts;

    @Min(1)
    private int dispatchClaimSeconds;

    @Min(1)
    private long deliveryTimeoutMillis = DEFAULT_DELIVERY_TIMEOUT_MILLIS;

    /**
     * 한 회차 100건이 모두 응답하지 않아도 5초씩 다섯 번(25초)에 끝나, 선점 리스 30초를 넘기지 않는 값이다.
     */
    @Min(1)
    private int maximumConcurrentDeliveries = DEFAULT_MAXIMUM_CONCURRENT_DELIVERIES;
}
