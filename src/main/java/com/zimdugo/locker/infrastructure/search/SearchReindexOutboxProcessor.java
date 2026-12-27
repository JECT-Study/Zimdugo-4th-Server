package com.zimdugo.locker.infrastructure.search;

import com.zimdugo.locker.infrastructure.persistence.SearchReindexOutboxEntity;
import com.zimdugo.locker.infrastructure.persistence.SearchReindexOutboxRepository;
import java.time.Duration;
import java.util.Collection;
import java.util.List;
import java.util.concurrent.Executor;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** 다시 색인할 장소를 업무 변경과 함께 저장하고, 전용 스레드에서 색인한다. */
@Slf4j
@Component
@RequiredArgsConstructor
public class SearchReindexOutboxProcessor {

    private static final int ROUND_SIZE = 100;
    private static final Duration ROUND_TIME_LIMIT = Duration.ofSeconds(10);
    private static final long FIRST_RETRY_SECONDS = 5;
    private static final long MAX_RETRY_SECONDS = 60;
    private static final int ALERT_ATTEMPTS = 5;

    private final SearchReindexOutboxRepository outboxRepository;
    private final LockerSuggestIndexSyncService indexSyncService;
    private final Executor searchReindexExecutor;

    @Transactional(propagation = Propagation.MANDATORY)
    public void record(Collection<Long> placeIds) {
        // 여러 장소를 함께 바꾸는 트랜잭션끼리 서로 기다리지 않도록 잠그는 순서를 맞춘다.
        placeIds.stream().sorted().forEach(outboxRepository::request);
    }

    /** 요청 스레드나 스케줄러 스레드가 Elasticsearch를 기다리지 않도록 전용 스레드에 맡긴다. */
    public void trigger() {
        searchReindexExecutor.execute(this::processDue);
    }

    private void processDue() {
        long startedAt = System.nanoTime();
        try {
            for (SearchReindexOutboxEntity request : outboxRepository.findDue(ROUND_SIZE)) {
                if (System.nanoTime() - startedAt > ROUND_TIME_LIMIT.toNanos()) {
                    return;
                }
                process(request);
            }
        } catch (Exception exception) {
            log.error("검색 재색인 요청 처리에 실패했습니다.", exception);
        }
    }

    private void process(SearchReindexOutboxEntity request) {
        Long placeId = request.getPlaceId();
        try {
            indexSyncService.reindexPlaces(List.of(placeId));
        } catch (Exception exception) {
            postpone(request, exception);
            return;
        }
        if (outboxRepository.complete(placeId, request.getRequestId()) == 0) {
            // 처리하는 동안 새 요청이 들어왔거나 다른 인스턴스가 먼저 끝냈다.
            // 방금 저장한 문서가 더 새로운 문서를 덮었을 수 있으므로 한 번 더 색인한다.
            outboxRepository.request(placeId);
        }
    }

    private void postpone(SearchReindexOutboxEntity request, Exception exception) {
        int attempts = request.getAttempts() + 1;
        long delaySeconds = retryDelaySeconds(attempts);
        outboxRepository.postpone(request.getPlaceId(), request.getRequestId(), delaySeconds);
        if (attempts >= ALERT_ATTEMPTS) {
            log.error("검색 재색인이 계속 실패합니다. placeId={}, attempts={}, 다음 시도={}초 뒤, 사유={}",
                request.getPlaceId(), attempts, delaySeconds, exception.toString());
        } else {
            log.warn("검색 재색인 실패. placeId={}, attempts={}, 다음 시도={}초 뒤, 사유={}",
                request.getPlaceId(), attempts, delaySeconds, exception.toString());
        }
    }

    private static long retryDelaySeconds(int attempts) {
        return attempts >= ALERT_ATTEMPTS ? MAX_RETRY_SECONDS : FIRST_RETRY_SECONDS << (attempts - 1);
    }
}
