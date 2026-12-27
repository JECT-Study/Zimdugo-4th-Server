package com.zimdugo.locker.infrastructure.search;

import lombok.RequiredArgsConstructor;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** 커밋 직후 처리하지 못했거나 실패한 재색인 요청을 다시 시도하게 한다. */
@Component
@RequiredArgsConstructor
public class SearchReindexOutboxScheduler {

    private final SearchReindexOutboxProcessor outboxProcessor;

    @Scheduled(fixedDelayString = "${search.reindex-outbox.fixed-delay-millis:5000}")
    public void retryPendingRequests() {
        outboxProcessor.trigger();
    }
}
