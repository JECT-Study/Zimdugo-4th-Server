package com.zimdugo.push.infrastructure.scheduler;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.willAnswer;
import static org.mockito.BDDMockito.willThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import com.zimdugo.push.config.PushReminderDispatchProperties;
import com.zimdugo.push.domain.PushLocale;
import com.zimdugo.push.domain.PushNotificationType;
import com.zimdugo.push.domain.PushSubscription;
import com.zimdugo.push.domain.WebPushSendResult;
import com.zimdugo.push.domain.WebPushSender;
import com.zimdugo.push.infrastructure.persistence.PushReminderJobEntity;
import com.zimdugo.push.infrastructure.persistence.PushReminderJobRepository;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.LongStream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

@Timeout(30)
class PushReminderDeliverySchedulerConcurrencyTest {

    private static final Instant NOW = Instant.parse("2026-08-28T12:00:00Z");
    private static final long WAIT_SECONDS = 5L;

    private final PushReminderJobRepository jobRepository = mock(PushReminderJobRepository.class);
    private final PushReminderDeliveryProcessor processor = mock(PushReminderDeliveryProcessor.class);
    private final AtomicReference<Instant> currentTime = new AtomicReference<>(NOW);

    @Test
    @DisplayName("응답이 늦는 구독이 있어도 뒤의 알림을 기다리게 하지 않는다")
    void deliversOthersWhileOneSubscriptionHangs() {
        givenDueJobs(3);
        CountDownLatch othersSent = new CountDownLatch(2);
        AtomicBoolean othersSentWhileFirstHangs = new AtomicBoolean();
        WebPushSender sender = (subscription, type, lockerId, lockerName) -> {
            if (lockerId == 1L) {
                othersSentWhileFirstHangs.set(await(othersSent));
                return WebPushSendResult.RETRYABLE_FAILURE;
            }
            othersSent.countDown();
            return WebPushSendResult.SENT;
        };

        scheduler(sender, 2).dispatchDueJobs();

        assertThat(othersSentWhileFirstHangs).isTrue();
        verify(processor).complete(candidate(1L), WebPushSendResult.RETRYABLE_FAILURE);
        verify(processor).complete(candidate(2L), WebPushSendResult.SENT);
        verify(processor).complete(candidate(3L), WebPushSendResult.SENT);
    }

    @Test
    @DisplayName("동시 발송 수와 선점해 둔 작업 수가 설정한 상한을 넘지 않는다")
    void limitsConcurrentDeliveriesAndClaims() {
        givenDueJobs(12);
        AtomicInteger claimed = new AtomicInteger();
        AtomicInteger maximumClaimed = new AtomicInteger();
        AtomicInteger sending = new AtomicInteger();
        AtomicInteger maximumSending = new AtomicInteger();
        CountDownLatch limitReached = new CountDownLatch(3);
        given(processor.prepare(anyLong())).willAnswer(invocation -> {
            maximumClaimed.accumulateAndGet(claimed.incrementAndGet(), Math::max);
            return candidate(invocation.getArgument(0));
        });
        willAnswer(invocation -> claimed.decrementAndGet()).given(processor).complete(any(), any());
        WebPushSender sender = (subscription, type, lockerId, lockerName) -> {
            maximumSending.accumulateAndGet(sending.incrementAndGet(), Math::max);
            limitReached.countDown();
            await(limitReached);
            sending.decrementAndGet();
            return WebPushSendResult.SENT;
        };

        scheduler(sender, 3).dispatchDueJobs();

        assertThat(maximumSending).hasValue(3);
        assertThat(maximumClaimed).hasValue(3);
        verify(processor, times(12)).complete(any(), any());
    }

    @Test
    @DisplayName("발송 중 인터럽트되면 진행 중 요청을 취소하고 남은 작업은 선점하지 않는다")
    void cancelsInFlightDeliveriesAndStopsClaimingWhenInterrupted() throws Exception {
        givenDueJobs(5);
        CountDownLatch sending = new CountDownLatch(2);
        AtomicInteger cancelled = new AtomicInteger();
        WebPushSender sender = (subscription, type, lockerId, lockerName) -> {
            sending.countDown();
            try {
                new CountDownLatch(1).await();
            } catch (InterruptedException exception) {
                cancelled.incrementAndGet();
                Thread.currentThread().interrupt();
            }
            return WebPushSendResult.RETRYABLE_FAILURE;
        };
        AtomicBoolean interruptPreserved = new AtomicBoolean();
        AtomicBoolean completedWhileInterrupted = new AtomicBoolean();
        willAnswer(invocation -> {
            completedWhileInterrupted.compareAndSet(false, Thread.currentThread().isInterrupted());
            return null;
        }).given(processor).complete(any(), any());
        Thread schedulerThread = Thread.ofPlatform().start(() -> {
            scheduler(sender, 2).dispatchDueJobs();
            interruptPreserved.set(Thread.currentThread().isInterrupted());
        });
        assertThat(await(sending)).isTrue();

        schedulerThread.interrupt();

        assertThat(schedulerThread.join(Duration.ofSeconds(WAIT_SECONDS))).isTrue();
        assertThat(cancelled).hasValue(2);
        assertThat(interruptPreserved).isTrue();
        assertThat(completedWhileInterrupted).isFalse();
        verify(processor).complete(candidate(1L), WebPushSendResult.RETRYABLE_FAILURE);
        verify(processor).complete(candidate(2L), WebPushSendResult.RETRYABLE_FAILURE);
        verify(processor, times(2)).prepare(anyLong());
    }

    @Test
    @DisplayName("선점 중 인터럽트되어도 진행 중이던 발송의 취소 결과를 기록한다")
    void recordsCancelledResultsWhenInterruptedWhileClaiming() {
        givenDueJobs(3);
        given(processor.prepare(2L)).willAnswer(invocation -> {
            Thread.currentThread().interrupt();
            return candidate(2L);
        });
        WebPushSender sender = (subscription, type, lockerId, lockerName) -> {
            await(new CountDownLatch(1));
            return WebPushSendResult.RETRYABLE_FAILURE;
        };

        scheduler(sender, 3).dispatchDueJobs();
        boolean interruptPreserved = Thread.interrupted();

        assertThat(interruptPreserved).isTrue();
        verify(processor).complete(candidate(1L), WebPushSendResult.RETRYABLE_FAILURE);
        verify(processor).complete(candidate(2L), WebPushSendResult.RETRYABLE_FAILURE);
        verify(processor, never()).prepare(3L);
    }

    @Test
    @ExtendWith(OutputCaptureExtension.class)
    @DisplayName("결과 기록에 실패하면 어느 작업인지 로그에 남긴다")
    void logsJobIdWhenRecordingFails(CapturedOutput output) {
        givenDueJobs(1);
        willThrow(new IllegalStateException("complete")).given(processor).complete(any(), any());

        scheduler((subscription, type, lockerId, lockerName) -> WebPushSendResult.SENT, 1).dispatchDueJobs();

        assertThat(output).contains("예약 푸시 발송 결과 기록 실패").contains("jobId=1");
    }

    @Test
    @DisplayName("한 건의 선점, 발송, 결과 기록에서 예외가 나도 다른 알림은 발송한다")
    void isolatesFailureOfEachDelivery() {
        givenDueJobs(4);
        willThrow(new IllegalStateException("prepare")).given(processor).prepare(1L);
        willThrow(new IllegalStateException("complete")).given(processor)
            .complete(candidate(3L), WebPushSendResult.SENT);
        WebPushSender sender = (subscription, type, lockerId, lockerName) -> {
            if (lockerId == 2L) {
                throw new IllegalStateException("send");
            }
            return WebPushSendResult.SENT;
        };

        scheduler(sender, 1).dispatchDueJobs();

        verify(processor).complete(candidate(2L), WebPushSendResult.RETRYABLE_FAILURE);
        verify(processor).complete(candidate(3L), WebPushSendResult.SENT);
        verify(processor).complete(candidate(4L), WebPushSendResult.SENT);
    }

    @Test
    @DisplayName("회차가 리스 시간을 넘기면 새로 선점하지 않고 진행 중인 발송만 마친다")
    void stopsClaimingAfterLeaseDuration() {
        givenDueJobs(3);
        given(processor.prepare(1L)).willAnswer(invocation -> {
            currentTime.set(NOW.plusSeconds(30));
            return candidate(1L);
        });

        scheduler((subscription, type, lockerId, lockerName) -> WebPushSendResult.SENT, 2).dispatchDueJobs();

        verify(processor).complete(candidate(1L), WebPushSendResult.SENT);
        verify(processor, never()).prepare(2L);
        verify(processor, never()).prepare(3L);
    }

    @Test
    @DisplayName("회차가 폐기 시간을 넘기면 다시 발송될 일이 없으므로 결과 기록을 기다리지 않는다")
    void skipsRecordingResultsAfterDeliveryTtl() {
        givenDueJobs(1);
        WebPushSender sender = (subscription, type, lockerId, lockerName) -> {
            currentTime.set(NOW.plusSeconds(60));
            return WebPushSendResult.SENT;
        };

        scheduler(sender, 1).dispatchDueJobs();

        verify(processor, never()).complete(any(), any());
    }

    private PushReminderDeliveryScheduler scheduler(WebPushSender sender, int maximumConcurrentDeliveries) {
        PushReminderDispatchProperties properties = new PushReminderDispatchProperties();
        properties.setDispatchClaimSeconds(30);
        properties.setDeliveryTtlSeconds(60);
        properties.setMaximumConcurrentDeliveries(maximumConcurrentDeliveries);
        Clock clock = mock(Clock.class);
        given(clock.instant()).willAnswer(invocation -> currentTime.get());
        given(clock.getZone()).willReturn(ZoneOffset.UTC);
        return new PushReminderDeliveryScheduler(jobRepository, processor, sender, properties, clock);
    }

    private void givenDueJobs(int count) {
        List<PushReminderJobEntity> jobs = LongStream.rangeClosed(1, count).mapToObj(this::job).toList();
        given(jobRepository.findDueJobs(any(), any(), any())).willReturn(jobs);
        given(processor.prepare(anyLong())).willAnswer(invocation -> candidate(invocation.getArgument(0)));
    }

    private PushReminderJobEntity job(Long id) {
        PushReminderJobEntity job = mock(PushReminderJobEntity.class);
        given(job.getId()).willReturn(id);
        return job;
    }

    private PushReminderDeliveryProcessor.DeliveryCandidate candidate(Long id) {
        String endpoint = "https://fcm.googleapis.com/fcm/send/" + id;
        return new PushReminderDeliveryProcessor.DeliveryCandidate(
            id,
            id,
            PushNotificationType.START,
            1,
            id,
            id,
            endpoint,
            new PushSubscription(endpoint, "p256dh", "auth", PushLocale.KO),
            "서울역 보관함"
        );
    }

    private boolean await(CountDownLatch latch) {
        try {
            return latch.await(WAIT_SECONDS, TimeUnit.SECONDS);
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            return false;
        }
    }
}
