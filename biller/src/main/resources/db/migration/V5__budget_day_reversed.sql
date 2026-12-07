-- 캠페인·예산일별 취소액(양수) ---------------------------------------------------
-- 서빙 쪽 소진 카운터는 취소를 모른다. collector가 스냅숏에서 이 값을 받아 카운터에서 빼고 본다.
-- spent_krw와 마찬가지로 파생값이다. 정본은 원장의 REVERSAL 행이고 재집계가 대조해 고친다.

ALTER TABLE budget_day
    ADD COLUMN reversed_krw BIGINT NOT NULL DEFAULT 0 CHECK (reversed_krw >= 0);

UPDATE budget_day b
SET reversed_krw = r.reversed_krw
FROM (
    SELECT campaign_id, budget_date, -SUM(amount_krw) AS reversed_krw
    FROM ledger_entry
    WHERE entry_type = 'REVERSAL'
    GROUP BY campaign_id, budget_date
) r
WHERE b.campaign_id = r.campaign_id AND b.budget_date = r.budget_date;

-- BUDGET_REVERSED: budget_day.reversed_krw ≠ 원장의 취소 합계 (원장 기준으로 자동 보정)
ALTER TABLE reconciliation_drift DROP CONSTRAINT reconciliation_drift_kind_check;
ALTER TABLE reconciliation_drift
    ADD CONSTRAINT reconciliation_drift_kind_check CHECK (kind IN ('BUDGET_SPENT', 'BUDGET_REVERSED', 'SETTLEMENT_TOTAL'));
