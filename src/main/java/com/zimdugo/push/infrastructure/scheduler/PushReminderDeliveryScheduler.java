package com.zimdugo.push.infrastructure.scheduler;

import com.zimdugo.push.config.PushReminderDispatchProperties;
import com.zimdugo.push.domain.PushReminderJobStatus;
import com.zimdugo.push.domain.WebPushSendResult;
import com.zimdugo.push.domain.WebPushSender;
import com.zimdugo.push.infrastructure.persistence.PushReminderJobEntity;
import com.zimdugo.push.infrastructure.persistence.PushReminderJobRepository;
import java.time.Clock;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletionService;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorCompletionService;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.PageRequest;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Slf4j
@Component
@RequiredArgsConstructor
public class PushReminderDeliveryScheduler {

    private static final int DUE_JOB_BATCH_SIZE = 100;
    private static final long CANCELLED_RESULT_WAIT_MILLIS = 1_000L;

    private final PushReminderJobRepository pushReminderJobRepository;
    private final PushReminderDeliveryProcessor pushReminderDeliveryProcessor;
    private final WebPushSender webPushSender;
    private final PushReminderDispatchProperties properties;
    private final Clock clock;

    @Scheduled(fixedDelayString = "${push.reminder.dispatch-fixed-delay-millis:1000}")
    public void dispatchDueJobs() {
        // 리스가 만료된 선점은 재시도 대기로 되돌려 서버 중단 뒤에도 발송 후보를 복구한다.
        Instant now = clock.instant();
        pushReminderJobRepository.requeueExpiredDispatches(
            PushReminderJobStatus.DISPATCHING, PushReminderJobStatus.PENDING, now
        );
        List<PushReminderJobEntity> jobs = pushReminderJobRepository
            .findDueJobs(PushReminderJobStatus.PENDING, now, PageRequest.of(0, DUE_JOB_BATCH_SIZE));
        if (!jobs.isEmpty()) {
            new DeliveryRound(now).run(jobs);
        }
    }

    /**
     * 선점과 결과 기록은 스케줄러 스레드가 한 건씩 처리하고, 푸시 서비스 응답을 기다리는 구간만 가상 스레드에서 동시에 실행한다.
     * 그래서 동시 발송 수와 관계없이 DB 커넥션은 한 개만 쓰고, 발송 취소용 인터럽트가 DB 작업을 끊지 않는다.
     */
    private final class DeliveryRound {

        private final Instant startedAt;
        private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
        private final CompletionService<Delivery> deliveries = new ExecutorCompletionService<>(executor);
        private final Map<Future<Delivery>, Long> inFlightJobIds = new HashMap<>();

        private DeliveryRound(Instant startedAt) {
            this.startedAt = startedAt;
        }

        private void run(List<PushReminderJobEntity> jobs) {
            try {
                for (PushReminderJobEntity job : jobs) {
                    // 빈자리가 난 뒤에 선점해 리스가 발송 대기 시간으로 소모되지 않게 한다.
                    if (inFlightJobIds.size() == properties.getMaximumConcurrentDeliveries()) {
                        recordNextResult();
                    }
                    if (Thread.interrupted()) {
                        throw new InterruptedException();
                    }
                    // DB가 느려 회차가 길어지면 남은 작업은 다음 회차에 맡기고 스케줄러 스레드를 돌려준다.
                    if (hasElapsed(properties.getDispatchClaimSeconds())) {
                        break;
                    }
                    claimAndSend(job.getId());
                }
                while (!inFlightJobIds.isEmpty()) {
                    recordNextResult();
                }
            } catch (InterruptedException exception) {
                cancelInFlightDeliveries();
                Thread.currentThread().interrupt();
            } finally {
                executor.shutdownNow();
            }
        }

        private void claimAndSend(Long jobId) {
            try {
                PushReminderDeliveryProcessor.DeliveryCandidate candidate =
                    pushReminderDeliveryProcessor.prepare(jobId);
                if (candidate != null) {
                    inFlightJobIds.put(deliveries.submit(() -> new Delivery(candidate, send(candidate))), jobId);
                }
            } catch (RuntimeException exception) {
                log.error("예약 푸시 선점 실패. jobId={}", jobId, exception);
            }
        }

        private void recordNextResult() throws InterruptedException {
            record(deliveries.take());
        }

        private void record(Future<Delivery> delivery) throws InterruptedException {
            Long jobId = inFlightJobIds.remove(delivery);
            // 폐기 시간이 지난 작업은 다시 발송되지 않으므로, DB 장애 중에 기록을 계속 기다리지 않는다.
            if (hasElapsed(properties.getDeliveryTtlSeconds())) {
                return;
            }
            try {
                pushReminderDeliveryProcessor.complete(delivery.get().candidate(), delivery.get().result());
            } catch (ExecutionException | RuntimeException exception) {
                log.error("예약 푸시 발송 결과 기록 실패. 리스 만료 후 다시 처리합니다. jobId={}", jobId, exception);
            }
        }

        private void cancelInFlightDeliveries() {
            executor.shutdownNow();
            try {
                while (!inFlightJobIds.isEmpty()) {
                    Future<Delivery> delivery =
                        deliveries.poll(CANCELLED_RESULT_WAIT_MILLIS, TimeUnit.MILLISECONDS);
                    if (delivery == null) {
                        return;
                    }
                    record(delivery);
                }
            } catch (InterruptedException exception) {
                log.warn("예약 푸시 취소 결과 기록 중단. 리스 만료 후 다시 처리합니다. jobIds={}", inFlightJobIds.values());
            }
        }

        private boolean hasElapsed(long seconds) {
            return !clock.instant().isBefore(startedAt.plusSeconds(seconds));
        }
    }

    private WebPushSendResult send(PushReminderDeliveryProcessor.DeliveryCandidate candidate) {
        if (Thread.currentThread().isInterrupted()) {
            return WebPushSendResult.RETRYABLE_FAILURE;
        }
        try {
            return webPushSender.send(
                candidate.subscription(), candidate.type(), candidate.lockerId(), candidate.lockerName()
            );
        } catch (RuntimeException exception) {
            log.error("예약 푸시 발송 실패. jobId={}", candidate.jobId(), exception);
            return WebPushSendResult.RETRYABLE_FAILURE;
        }
    }

    private record Delivery(
        PushReminderDeliveryProcessor.DeliveryCandidate candidate,
        WebPushSendResult result
    ) {
    }
}
