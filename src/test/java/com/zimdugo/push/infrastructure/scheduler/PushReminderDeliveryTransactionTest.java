package com.zimdugo.push.infrastructure.scheduler;

import static org.assertj.core.api.Assertions.assertThat;

import com.zaxxer.hikari.HikariDataSource;
import com.zimdugo.push.config.PushReminderDispatchProperties;
import com.zimdugo.push.domain.PushLocale;
import com.zimdugo.push.domain.PushLockerNameReader;
import com.zimdugo.push.domain.PushNotificationType;
import com.zimdugo.push.domain.PushReminderJobStatus;
import com.zimdugo.push.domain.PushReminderSaveCommand;
import com.zimdugo.push.domain.WebPushSendResult;
import com.zimdugo.push.domain.WebPushSender;
import com.zimdugo.push.infrastructure.persistence.PushReminderEntity;
import com.zimdugo.push.infrastructure.persistence.PushReminderJobEntity;
import com.zimdugo.push.infrastructure.persistence.PushReminderJobRepository;
import com.zimdugo.push.infrastructure.persistence.PushReminderRepository;
import com.zimdugo.push.infrastructure.persistence.PushSubscriptionEntity;
import com.zimdugo.push.infrastructure.persistence.PushSubscriptionRepository;
import java.time.Clock;
import java.time.Instant;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

@Testcontainers(disabledWithoutDocker = true)
@DataJpaTest(properties = "spring.test.database.replace=NONE")
@Import({PushReminderDeliveryProcessor.class, PushReminderDeliveryTransactionTest.DeliveryConfiguration.class})
@Transactional(propagation = Propagation.NOT_SUPPORTED)
@Timeout(60)
class PushReminderDeliveryTransactionTest {

    private static final long DEVICE_ID = 1L;
    private static final long WAIT_SECONDS = 5L;

    @Container
    private static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>(
        DockerImageName.parse("postgis/postgis:16-3.4").asCompatibleSubstituteFor("postgres")
    );

    @Autowired
    private PushReminderJobRepository jobRepository;

    @Autowired
    private PushReminderRepository reminderRepository;

    @Autowired
    private PushSubscriptionRepository subscriptionRepository;

    @Autowired
    private PushReminderDeliveryProcessor processor;

    @Autowired
    private PushReminderDispatchProperties properties;

    @Autowired
    private HikariDataSource dataSource;

    @DynamicPropertySource
    static void databaseProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        registry.add("spring.jpa.hibernate.ddl-auto", () -> "create");
    }

    @AfterEach
    void deleteAll() {
        jobRepository.deleteAll();
        reminderRepository.deleteAll();
        subscriptionRepository.deleteAll();
    }

    @Test
    @DisplayName("같은 기기의 알림이 동시에 만료 응답을 받아도 구독을 한 번 지우고 모두 폐기한다")
    void discardsConcurrentJobsOfSameExpiredSubscription() {
        subscriptionRepository.save(subscription(DEVICE_ID));
        PushReminderEntity reminder = reminderRepository.save(reminder(DEVICE_ID));
        saveJob(reminder, PushNotificationType.START);
        saveJob(reminder, PushNotificationType.BEFORE_END);
        saveJob(reminder, PushNotificationType.END);
        CountDownLatch allSending = new CountDownLatch(3);

        dispatch((subscription, type, lockerId, lockerName) -> {
            allSending.countDown();
            await(allSending);
            return WebPushSendResult.SUBSCRIPTION_EXPIRED;
        });

        assertThat(allSending.getCount()).isZero();
        assertThat(subscriptionRepository.findAll()).isEmpty();
        assertThat(jobRepository.findAll())
            .hasSize(3)
            .allMatch(job -> job.getStatus() == PushReminderJobStatus.DISCARDED && job.getAttemptCount() == 1);
    }

    @Test
    @DisplayName("동시에 여러 건을 보내는 동안 DB 커넥션을 쥐고 있지 않는다")
    void holdsNoConnectionWhileSending() {
        int jobCount = 12;
        for (long deviceId = 1; deviceId <= jobCount; deviceId++) {
            subscriptionRepository.save(subscription(deviceId));
            saveJob(reminderRepository.save(reminder(deviceId)), PushNotificationType.START);
        }
        CountDownLatch allSending = new CountDownLatch(jobCount);
        AtomicInteger activeConnections = new AtomicInteger(-1);

        dispatch((subscription, type, lockerId, lockerName) -> {
            allSending.countDown();
            await(allSending);
            if (lockerId == 1L) {
                activeConnections.set(awaitIdlePool());
            } else {
                await(new CountDownLatch(1), 500);
            }
            return WebPushSendResult.SENT;
        });

        assertThat(allSending.getCount()).isZero();
        assertThat(activeConnections).hasValue(0);
        assertThat(jobRepository.findAll())
            .hasSize(jobCount)
            .allMatch(job -> job.getStatus() == PushReminderJobStatus.SENT);
    }

    private void dispatch(WebPushSender sender) {
        new PushReminderDeliveryScheduler(jobRepository, processor, sender, properties, Clock.systemUTC())
            .dispatchDueJobs();
    }

    private int awaitIdlePool() {
        // 마지막 선점 트랜잭션이 커넥션을 돌려줄 짧은 시간만 기다린다.
        int active = dataSource.getHikariPoolMXBean().getActiveConnections();
        for (int retry = 0; retry < 20 && active > 0; retry++) {
            await(new CountDownLatch(1), 10);
            active = dataSource.getHikariPoolMXBean().getActiveConnections();
        }
        return active;
    }

    private PushSubscriptionEntity subscription(long deviceId) {
        return new PushSubscriptionEntity(
            deviceId, "https://fcm.googleapis.com/fcm/send/" + deviceId, "p256dh", "auth", PushLocale.KO
        );
    }

    private PushReminderEntity reminder(long deviceId) {
        Instant now = Instant.now();
        return new PushReminderEntity(
            new PushReminderSaveCommand(deviceId, deviceId, now.minusSeconds(60), now, 1, null)
        );
    }

    private void saveJob(PushReminderEntity reminder, PushNotificationType type) {
        jobRepository.save(new PushReminderJobEntity(reminder.getId(), type, Instant.now().minusSeconds(1)));
    }

    private void await(CountDownLatch latch) {
        await(latch, TimeUnit.SECONDS.toMillis(WAIT_SECONDS));
    }

    private void await(CountDownLatch latch, long millis) {
        try {
            latch.await(millis, TimeUnit.MILLISECONDS);
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
        }
    }

    @TestConfiguration
    static class DeliveryConfiguration {

        @Bean
        PushReminderDispatchProperties pushReminderDispatchProperties() {
            PushReminderDispatchProperties properties = new PushReminderDispatchProperties();
            properties.setDeliveryTtlSeconds(60);
            properties.setDeliveryRetryDelaySeconds(5);
            properties.setMaximumDeliveryAttempts(3);
            properties.setDispatchClaimSeconds(30);
            return properties;
        }

        @Bean
        Clock clock() {
            return Clock.systemUTC();
        }

        @Bean
        PushLockerNameReader pushLockerNameReader() {
            return (lockerId, locale) -> "서울역 보관함";
        }
    }
}
