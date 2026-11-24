-- 노출 집계 (과금과 무관한 근사값) ---------------------------------------------

CREATE TABLE impression_day (
    campaign_id BIGINT NOT NULL,
    stat_date   DATE   NOT NULL,
    impressions BIGINT NOT NULL DEFAULT 0,
    PRIMARY KEY (campaign_id, stat_date)
);
