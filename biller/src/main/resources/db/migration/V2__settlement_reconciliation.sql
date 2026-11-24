-- 정산 ----------------------------------------------------------------------

CREATE TABLE settlement (
    id              BIGSERIAL PRIMARY KEY,
    advertiser_id   BIGINT      NOT NULL REFERENCES advertiser (id),
    settlement_date DATE        NOT NULL,
    charge_krw      BIGINT      NOT NULL,
    reversal_krw    BIGINT      NOT NULL,
    net_krw         BIGINT      NOT NULL,
    charged_clicks  BIGINT      NOT NULL,
    unbilled_clicks BIGINT      NOT NULL,
    reversed_clicks BIGINT      NOT NULL,
    -- 발생일이 정산일보다 앞선 행 수(마감 뒤 도착분).
    late_entries    BIGINT      NOT NULL,
    closed_at       TIMESTAMPTZ NOT NULL DEFAULT now(),
    CONSTRAINT settlement_once UNIQUE (advertiser_id, settlement_date),
    CONSTRAINT settlement_net CHECK (net_krw = charge_krw + reversal_krw)
);

-- 재집계 --------------------------------------------------------------------

CREATE TABLE reconciliation_run (
    id          BIGSERIAL PRIMARY KEY,
    from_date   DATE        NOT NULL,
    to_date     DATE        NOT NULL,
    checked     INT         NOT NULL DEFAULT 0,
    drift_count INT         NOT NULL DEFAULT 0,
    started_at  TIMESTAMPTZ NOT NULL DEFAULT now(),
    finished_at TIMESTAMPTZ
);

CREATE TABLE reconciliation_drift (
    id            BIGSERIAL PRIMARY KEY,
    run_id        BIGINT      NOT NULL REFERENCES reconciliation_run (id),
    -- BUDGET_SPENT: budget_day.spent_krw ≠ 원장 합계 (원장 기준으로 자동 보정)
    -- SETTLEMENT_TOTAL: 마감된 settlement.net_krw ≠ 원장 합계 (보정하지 않고 알린다)
    kind          TEXT        NOT NULL CHECK (kind IN ('BUDGET_SPENT', 'SETTLEMENT_TOTAL')),
    campaign_id   BIGINT,
    advertiser_id BIGINT,
    target_date   DATE        NOT NULL,
    ledger_krw    BIGINT      NOT NULL,
    derived_krw   BIGINT      NOT NULL,
    corrected     BOOLEAN     NOT NULL,
    detected_at   TIMESTAMPTZ NOT NULL DEFAULT now()
);
