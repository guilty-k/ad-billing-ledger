-- 광고주와 캠페인 -----------------------------------------------------------

CREATE TABLE advertiser (
    id         BIGSERIAL PRIMARY KEY,
    name       TEXT        NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE TABLE campaign (
    id                    BIGSERIAL PRIMARY KEY,
    advertiser_id         BIGINT      NOT NULL REFERENCES advertiser (id),
    name                  TEXT        NOT NULL,
    cpc_krw               BIGINT      NOT NULL CHECK (cpc_krw > 0),
    daily_budget_krw      BIGINT      NOT NULL CHECK (daily_budget_krw >= 0),
    frequency_cap_per_day INT         NOT NULL DEFAULT 0 CHECK (frequency_cap_per_day >= 0),
    pacing_mode           TEXT        NOT NULL DEFAULT 'EVEN' CHECK (pacing_mode IN ('EVEN', 'ASAP')),
    landing_url           TEXT        NOT NULL,
    status                TEXT        NOT NULL DEFAULT 'ACTIVE' CHECK (status IN ('ACTIVE', 'PAUSED')),
    start_at              TIMESTAMPTZ NOT NULL,
    end_at                TIMESTAMPTZ NOT NULL,
    created_at            TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at            TIMESTAMPTZ NOT NULL DEFAULT now(),
    CHECK (end_at > start_at)
);

CREATE INDEX campaign_serving_idx ON campaign (status, start_at, end_at);

-- 파생 잔액: 캠페인·예산일별 소진액 -------------------------------------------
-- 정본은 ledger_entry다. 이 표는 "예산이 남았는가"를 행 하나로 답하려고 두는 파생값이고,
-- 재집계 배치가 원장 합계와 대조해 어긋나면 원장 기준으로 고친다.

CREATE TABLE budget_day (
    campaign_id     BIGINT      NOT NULL REFERENCES campaign (id),
    budget_date     DATE        NOT NULL,
    limit_krw       BIGINT      NOT NULL CHECK (limit_krw >= 0),
    spent_krw       BIGINT      NOT NULL DEFAULT 0 CHECK (spent_krw >= 0),
    charged_clicks  BIGINT      NOT NULL DEFAULT 0,
    unbilled_clicks BIGINT      NOT NULL DEFAULT 0,
    updated_at      TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (campaign_id, budget_date),
    -- 코드가 틀려도 예산을 넘겨 과금하는 커밋은 DB가 거부한다.
    CONSTRAINT budget_day_within_limit CHECK (spent_krw <= limit_krw)
);

-- 과금 원장 ------------------------------------------------------------------
-- INSERT만 한다. 취소는 음수 금액의 REVERSAL 행을 새로 넣는다.

CREATE TABLE ledger_entry (
    id                BIGSERIAL PRIMARY KEY,
    -- 멱등 키. 클릭 과금은 'click:<event_id>', 취소는 'reversal:<event_id>'.
    idempotency_key   TEXT        NOT NULL,
    entry_type        TEXT        NOT NULL,
    event_id          TEXT        NOT NULL,
    campaign_id       BIGINT      NOT NULL REFERENCES campaign (id),
    advertiser_id     BIGINT      NOT NULL REFERENCES advertiser (id),
    amount_krw        BIGINT      NOT NULL,
    reason            TEXT,
    -- 예산 귀속일: 클릭이 일어난 날(KST).
    budget_date       DATE        NOT NULL,
    -- 정산 귀속일: 기록 시점에 열려 있는 가장 이른 정산일. 마감 뒤에 도착한 건은 다음 정산의 조정 항목이 된다.
    settlement_date   DATE        NOT NULL,
    occurred_at       TIMESTAMPTZ NOT NULL,
    recorded_at       TIMESTAMPTZ NOT NULL DEFAULT now(),
    reverses_entry_id BIGINT REFERENCES ledger_entry (id),
    -- 어느 메시지에서 나온 행인지 추적한다(API로 만든 행은 NULL).
    source_partition  INT,
    source_offset     BIGINT,
    CONSTRAINT ledger_entry_idempotency_key UNIQUE (idempotency_key),
    CONSTRAINT ledger_entry_shape CHECK (
        (entry_type = 'CHARGE' AND amount_krw > 0 AND reverses_entry_id IS NULL)
        OR (entry_type = 'UNBILLED' AND amount_krw = 0 AND reverses_entry_id IS NULL AND reason IS NOT NULL)
        OR (entry_type = 'REVERSAL' AND amount_krw < 0 AND reverses_entry_id IS NOT NULL AND reason IS NOT NULL)
    ),
    CONSTRAINT ledger_entry_settles_on_or_after_budget CHECK (settlement_date >= budget_date)
);

-- 과금 1건은 한 번만 취소된다.
CREATE UNIQUE INDEX ledger_entry_single_reversal ON ledger_entry (reverses_entry_id) WHERE reverses_entry_id IS NOT NULL;
CREATE INDEX ledger_entry_budget_idx ON ledger_entry (campaign_id, budget_date);
CREATE INDEX ledger_entry_settlement_idx ON ledger_entry (settlement_date, advertiser_id);
CREATE INDEX ledger_entry_event_idx ON ledger_entry (event_id);

CREATE FUNCTION ledger_entry_is_append_only() RETURNS trigger AS
$$
BEGIN
    RAISE EXCEPTION 'ledger_entry is append-only: % is not allowed', TG_OP
        USING ERRCODE = 'integrity_constraint_violation';
END;
$$ LANGUAGE plpgsql;

CREATE TRIGGER ledger_entry_append_only
    BEFORE UPDATE OR DELETE ON ledger_entry
    FOR EACH ROW EXECUTE FUNCTION ledger_entry_is_append_only();

CREATE TRIGGER ledger_entry_no_truncate
    BEFORE TRUNCATE ON ledger_entry
    FOR EACH STATEMENT EXECUTE FUNCTION ledger_entry_is_append_only();

-- 정산 커서 -----------------------------------------------------------------
-- settlement_cursor는 행이 하나뿐이다. 과금 트랜잭션은 이 행을 공유 잠금으로 읽고,
-- 마감 트랜잭션은 배타 잠금으로 잡는다. 그래서 마감 합계에 빠진 채 마감일로 기록되는 원장 행이 생기지 않는다.

CREATE TABLE settlement_cursor (
    id             BOOLEAN PRIMARY KEY DEFAULT TRUE CHECK (id),
    closed_through DATE NOT NULL
);

INSERT INTO settlement_cursor (closed_through) VALUES (DATE '2000-01-01');
