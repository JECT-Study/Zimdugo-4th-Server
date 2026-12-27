package com.zimdugo.locker.infrastructure.persistence;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.Instant;
import java.util.UUID;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;

/** 검색 문서를 다시 만들어야 하는 장소. 장소마다 한 행이고, 색인이 끝나면 지운다. */
@Entity
@Table(name = "search_reindex_outbox")
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class SearchReindexOutboxEntity {

    @Id
    @Column(name = "place_id")
    private Long placeId;

    /** 요청마다 새로 바뀌는 값. 처리하는 동안 같은 장소가 또 바뀌었는지 구분한다. */
    @Column(name = "request_id", nullable = false)
    private UUID requestId;

    @Column(nullable = false)
    private int attempts;

    @Column(name = "next_attempt_at", nullable = false)
    private Instant nextAttemptAt;
}
