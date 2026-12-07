-- 무효 클릭 판정 재료 ----------------------------------------------------------
-- 과금 금액과 무관한 속성(누가, 어떤 기기로)은 원장에 두지 않는다. 보존 기간이 원장보다 짧고,
-- 지워도 정산 증명에는 영향이 없어야 하기 때문이다. 원장과 같은 트랜잭션에서 넣는다.
-- user_id가 빈 클릭은 판정할 수 없으므로 넣지 않는다.

CREATE TABLE click_trace (
    -- 스캔 범위를 자르는 번호. 커밋 순서와 다를 수 있어서 상한은 정산 커서 잠금 아래에서 읽는다.
    id          BIGSERIAL PRIMARY KEY,
    event_id    TEXT        NOT NULL,
    campaign_id BIGINT      NOT NULL,
    user_id     TEXT        NOT NULL CHECK (user_id <> ''),
    device_type TEXT        NOT NULL DEFAULT '',
    occurred_at TIMESTAMPTZ NOT NULL,
    recorded_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    CONSTRAINT click_trace_event UNIQUE (event_id)
);

CREATE INDEX click_trace_pair_idx ON click_trace (campaign_id, user_id, occurred_at);

-- 어디까지 스캔했는가(행 하나).
CREATE TABLE invalid_click_cursor (
    id            BOOLEAN PRIMARY KEY DEFAULT TRUE CHECK (id),
    last_trace_id BIGINT NOT NULL DEFAULT 0
);

INSERT INTO invalid_click_cursor DEFAULT VALUES;

CREATE TABLE invalid_click_run (
    id             BIGSERIAL PRIMARY KEY,
    rule           TEXT        NOT NULL,
    window_seconds BIGINT      NOT NULL,
    -- 이번에 새로 본 click_trace 범위: (from_trace_id, to_trace_id]
    from_trace_id  BIGINT      NOT NULL,
    to_trace_id    BIGINT      NOT NULL,
    scanned        BIGINT      NOT NULL,
    -- 무효로 판정됐고 과금이 살아 있던 클릭 수
    flagged        BIGINT      NOT NULL,
    -- 이번 실행이 실제로 취소한 건수와 금액(다른 실행이 먼저 취소한 건은 빠진다)
    reversed       BIGINT      NOT NULL,
    reversed_krw   BIGINT      NOT NULL,
    started_at     TIMESTAMPTZ NOT NULL,
    finished_at    TIMESTAMPTZ NOT NULL DEFAULT now()
);
