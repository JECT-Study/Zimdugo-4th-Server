package com.zimdugo.locker.infrastructure.persistence;

import java.util.List;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Transactional;

public interface SearchReindexOutboxRepository extends JpaRepository<SearchReindexOutboxEntity, Long> {

    @Transactional
    @Modifying
    @Query(value = """
        INSERT INTO search_reindex_outbox (place_id, request_id, attempts, next_attempt_at)
        VALUES (:placeId, gen_random_uuid(), 0, now())
        ON CONFLICT (place_id) DO UPDATE
        SET request_id = EXCLUDED.request_id,
            attempts = 0,
            next_attempt_at = EXCLUDED.next_attempt_at
        """, nativeQuery = true)
    void request(@Param("placeId") Long placeId);

    @Query(value = """
        SELECT *
        FROM search_reindex_outbox
        WHERE next_attempt_at <= now()
        ORDER BY next_attempt_at, place_id
        LIMIT :limit
        """, nativeQuery = true)
    List<SearchReindexOutboxEntity> findDue(@Param("limit") int limit);

    /** 읽었던 요청이 그대로일 때만 지운다. */
    @Transactional
    @Modifying
    @Query(value = """
        DELETE FROM search_reindex_outbox
        WHERE place_id = :placeId AND request_id = :requestId
        """, nativeQuery = true)
    int complete(@Param("placeId") Long placeId, @Param("requestId") UUID requestId);

    @Transactional
    @Modifying
    @Query(value = """
        UPDATE search_reindex_outbox
        SET attempts = attempts + 1,
            next_attempt_at = now() + :delaySeconds * INTERVAL '1 second'
        WHERE place_id = :placeId AND request_id = :requestId
        """, nativeQuery = true)
    void postpone(
        @Param("placeId") Long placeId,
        @Param("requestId") UUID requestId,
        @Param("delaySeconds") long delaySeconds
    );
}
