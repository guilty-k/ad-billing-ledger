package adledger.biller.reconciliation

import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Service

data class InvariantResult(val name: String, val description: String, val violations: Long) {
    val ok: Boolean get() = violations == 0L
}

data class LedgerTotals(
    val entries: Long,
    val chargedClicks: Long,
    val unbilledClicks: Long,
    val reversals: Long,
    val netKrw: Long,
)

data class InvariantReport(val ok: Boolean, val totals: LedgerTotals, val invariants: List<InvariantResult>)

/**
 * 원장이 지켜야 하는 불변식을 SQL로 직접 센다. 부하·장애 주입 뒤에 "돈이 맞는가"를 확인하는 용도다.
 * 전부 읽기 전용이고, 위반 건수가 0이어야 정상이다.
 */
@Service
class InvariantChecker(private val jdbc: JdbcClient) {

    fun check(): InvariantReport {
        val results = CHECKS.map { (name, description, sql) ->
            InvariantResult(name, description, jdbc.sql(sql).query(Long::class.java).single())
        }
        val totals = jdbc.sql(
            """
            SELECT COUNT(*) AS entries,
                   COUNT(*) FILTER (WHERE entry_type = 'CHARGE') AS charged,
                   COUNT(*) FILTER (WHERE entry_type = 'UNBILLED') AS unbilled,
                   COUNT(*) FILTER (WHERE entry_type = 'REVERSAL') AS reversals,
                   COALESCE(SUM(amount_krw), 0) AS net
            FROM ledger_entry
            """,
        ).query { rs, _ ->
            LedgerTotals(rs.getLong("entries"), rs.getLong("charged"), rs.getLong("unbilled"), rs.getLong("reversals"), rs.getLong("net"))
        }.single()
        return InvariantReport(results.all { it.ok }, totals, results)
    }

    private data class Check(val name: String, val description: String, val sql: String)

    companion object {
        private val CHECKS = listOf(
            Check(
                "click_recorded_once",
                "클릭 1건(event_id)은 원장에 CHARGE 또는 UNBILLED 한 행만 남는다",
                """
                SELECT COUNT(*) FROM (
                    SELECT event_id FROM ledger_entry WHERE entry_type IN ('CHARGE', 'UNBILLED')
                    GROUP BY event_id HAVING COUNT(*) > 1
                ) d
                """,
            ),
            Check(
                "spend_within_budget",
                "캠페인·예산일의 원장 합계는 그날 한도를 넘지 않는다",
                """
                SELECT COUNT(*) FROM (
                    SELECT campaign_id, budget_date, SUM(amount_krw) AS ledger_krw
                    FROM ledger_entry GROUP BY campaign_id, budget_date
                ) l JOIN budget_day b USING (campaign_id, budget_date)
                WHERE l.ledger_krw > b.limit_krw
                """,
            ),
            Check(
                "derived_spend_matches_ledger",
                "파생 잔액(budget_day.spent_krw)은 원장 합계와 같다",
                """
                SELECT COUNT(*) FROM budget_day b
                FULL JOIN (
                    SELECT campaign_id, budget_date, SUM(amount_krw) AS ledger_krw
                    FROM ledger_entry GROUP BY campaign_id, budget_date
                ) l USING (campaign_id, budget_date)
                WHERE COALESCE(b.spent_krw, -1) <> COALESCE(l.ledger_krw, 0)
                """,
            ),
            Check(
                "derived_reversed_matches_ledger",
                "파생 취소액(budget_day.reversed_krw)은 원장의 취소 합계와 같다",
                """
                SELECT COUNT(*) FROM budget_day b
                FULL JOIN (
                    SELECT campaign_id, budget_date, -SUM(amount_krw) AS reversed_krw
                    FROM ledger_entry WHERE entry_type = 'REVERSAL' GROUP BY campaign_id, budget_date
                ) l USING (campaign_id, budget_date)
                WHERE COALESCE(b.reversed_krw, 0) <> COALESCE(l.reversed_krw, 0)
                """,
            ),
            Check(
                "reversal_matches_charge",
                "취소는 원래 과금액과 크기가 같고 부호만 반대다",
                """
                SELECT COUNT(*) FROM ledger_entry r
                JOIN ledger_entry c ON c.id = r.reverses_entry_id
                WHERE r.entry_type = 'REVERSAL' AND (c.entry_type <> 'CHARGE' OR r.amount_krw <> -c.amount_krw)
                """,
            ),
            Check(
                "closed_settlement_matches_ledger",
                "마감된 정산 금액은 그 정산일의 원장 합계와 같다",
                """
                SELECT COUNT(*) FROM settlement s
                FULL JOIN (
                    SELECT advertiser_id, settlement_date, SUM(amount_krw) AS ledger_krw
                    FROM ledger_entry
                    WHERE settlement_date <= (SELECT closed_through FROM settlement_cursor)
                    GROUP BY advertiser_id, settlement_date
                ) l USING (advertiser_id, settlement_date)
                WHERE COALESCE(l.ledger_krw, 0) <> COALESCE(s.net_krw, 0)
                """,
            ),
        )
    }
}
