-- 운영에서는 이 테이블을 쓰는 버전을 배포하기 전에 직접 실행한다. 여러 번 실행해도 안전하다.
CREATE TABLE IF NOT EXISTS public.search_reindex_outbox (
    place_id BIGINT PRIMARY KEY,
    request_id UUID NOT NULL,
    attempts INTEGER NOT NULL,
    next_attempt_at TIMESTAMP(6) WITH TIME ZONE NOT NULL
);;
