package adledger.biller.ledger

import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Repository

@Repository
class BudgetRepository(private val jdbc: JdbcClient) {

    /**
     * 캠페인·예산일 행을 잠그고 읽는다. 행이 없으면 그날의 한도로 만든 뒤 잠근다.
     * 이 잠금이 같은 캠페인·예산일의 과금·취소·재집계를 한 줄로 세운다.
     */
    fun lock(key: BudgetKey, limitIfAbsent: Long): BudgetDay =
        selectForUpdate(key) ?: run {
            jdbc.sql(
                """
                INSERT INTO budget_day (campaign_id, budget_date, limit_krw)
                VALUES (:campaignId, :budgetDate, :limit)
                ON CONFLICT (campaign_id, budget_date) DO NOTHING
                """,
            )
                .param("campaignId", key.campaignId)
                .param("budgetDate", key.budgetDate)
                .param("limit", limitIfAbsent)
                .update()
            checkNotNull(selectForUpdate(key)) { "budget_day row missing after insert: $key" }
        }

    fun lockExisting(key: BudgetKey): BudgetDay? = selectForUpdate(key)

    fun apply(key: BudgetKey, spentDelta: Long, chargedDelta: Int, unbilledDelta: Int, reversedDelta: Long = 0) {
        jdbc.sql(
            """
            UPDATE budget_day
            SET spent_krw = spent_krw + :spent,
                charged_clicks = charged_clicks + :charged,
                unbilled_clicks = unbilled_clicks + :unbilled,
                reversed_krw = reversed_krw + :reversed,
                updated_at = now()
            WHERE campaign_id = :campaignId AND budget_date = :budgetDate
            """,
        )
            .param("spent", spentDelta)
            .param("charged", chargedDelta)
            .param("unbilled", unbilledDelta)
            .param("reversed", reversedDelta)
            .param("campaignId", key.campaignId)
            .param("budgetDate", key.budgetDate)
            .update()
    }

    fun overwrite(key: BudgetKey, totals: BudgetTotals) {
        jdbc.sql(
            """
            UPDATE budget_day
            SET spent_krw = :spent, charged_clicks = :charged, unbilled_clicks = :unbilled,
                reversed_krw = :reversed, updated_at = now()
            WHERE campaign_id = :campaignId AND budget_date = :budgetDate
            """,
        )
            .param("spent", totals.spentKrw)
            .param("charged", totals.chargedClicks)
            .param("unbilled", totals.unbilledClicks)
            .param("reversed", totals.reversedKrw)
            .param("campaignId", key.campaignId)
            .param("budgetDate", key.budgetDate)
            .update()
    }

    /** 오늘 한도를 바꾼다. 이미 쓴 금액 아래로는 내리지 않는다. */
    fun changeLimit(key: BudgetKey, newLimit: Long): Long? =
        jdbc.sql(
            """
            UPDATE budget_day
            SET limit_krw = GREATEST(:limit, spent_krw), updated_at = now()
            WHERE campaign_id = :campaignId AND budget_date = :budgetDate
            RETURNING limit_krw
            """,
        )
            .param("limit", newLimit)
            .param("campaignId", key.campaignId)
            .param("budgetDate", key.budgetDate)
            .query(Long::class.java)
            .optional()
            .orElse(null)

    private fun selectForUpdate(key: BudgetKey): BudgetDay? =
        jdbc.sql(
            """
            SELECT limit_krw, spent_krw, reversed_krw FROM budget_day
            WHERE campaign_id = :campaignId AND budget_date = :budgetDate
            FOR UPDATE
            """,
        )
            .param("campaignId", key.campaignId)
            .param("budgetDate", key.budgetDate)
            .query { rs, _ -> BudgetDay(key, rs.getLong("limit_krw"), rs.getLong("spent_krw"), rs.getLong("reversed_krw")) }
            .optional()
            .orElse(null)
}
