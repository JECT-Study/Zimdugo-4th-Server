package com.zimdugo.admin.i18n;

import com.zimdugo.locker.infrastructure.search.SearchReindexOutboxProcessor;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

@Component
@RequiredArgsConstructor
public class LockerContentI18nIndexListener {

    private final SearchReindexOutboxProcessor outboxProcessor;

    @TransactionalEventListener(phase = TransactionPhase.BEFORE_COMMIT)
    public void record(LockerContentI18nChangedEvent event) {
        outboxProcessor.record(event.placeIds());
    }

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void reindex(LockerContentI18nChangedEvent event) {
        outboxProcessor.trigger();
    }
}
