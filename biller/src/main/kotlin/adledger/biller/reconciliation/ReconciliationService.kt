package adledger.biller.reconciliation

import adledger.biller.ledger.BudgetKey
import adledger.biller.ledger.BudgetRepository
import adledger.biller.ledger.LedgerRepository
import io.micrometer.core.instrument.MeterRegistry
import org.slf4j.LoggerFactory
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Service
import org.springframework.transaction.support.TransactionTemplate
import java.time.Instant
import java.time.LocalDate
import java.time.OffsetDateTime

enum class DriftKind { BUDGET_SPENT, BUDGET_REVERSED, SETTLEMENT_TOTAL }

data class Drift(
    val kind: DriftKind,
    val campaignId: Long?,
    val advertiserId: Long?,
    val targetDate: LocalDate,
    val ledgerKrw: Long,
    val derivedKrw: Long,
    val corrected: Boolean,
)

data class ReconciliationRun(
    val id: Long,
    val fromDate: LocalDate,
    val toDate: LocalDate,
    val checked: Int,
    val driftCount: Int,
    val startedAt: Instant,
    val finishedAt: Instant?,
    val drifts: List<Drift> = emptyList(),
)

/**
 * 재집계. 원장(정본)을 다시 더해 파생값과 대조한다.
 *
 * - budget_day.spent_krw ≠ 원장 합계, budget_day.reversed_krw ≠ 원장의 취소 합계 → 원장 기준으로 고치고 기록한다.
 * - 마감된 settlement.net_krw ≠ 원장 합계 → 고치지 않고 기록만 한다. 마감 금액은 이미 광고주에게 나간 숫자라 사람이 봐야 한다.
 *
 * 정상이라면 드리프트는 0건이다. 0이 아니면 코드나 운영 중 수작업에 문제가 있다는 신호다.
 */
@Service
class ReconciliationService(
    private val jdbc: JdbcClient,
    private val ledger: LedgerRepository,
    private val budgets: BudgetRepository,
    private val transactions: TransactionTemplate,
    meters: MeterRegistry,
) {
    private val log = LoggerFactory.getLogger(javaClass)
    private val driftCounter = meters.counter("adledger.reconciliation.drift")

    fun run(from: LocalDate, to: LocalDate): ReconciliationRun {
        val runId = jdbc.sql("INSERT INTO reconciliation_run (from_date, to_date) VALUES (:from, :to) RETURNING id")
            .param("from", from)
            .param("to", to)
            .query(Long::class.java)
            .single()

        val checked = jdbc.sql("SELECT COUNT(*) FROM budget_day WHERE budget_date BETWEEN :from AND :to")
            .param("from", from)
            .param("to", to)
            .query(Int::class.java)
            .single()

        val drifts = budgetCandidates(from, to).flatMap { key -> reconcileBudget(runId, key) } + settlementDrifts(runId)

        if (drifts.isNotEmpty()) {
            driftCounter.increment(drifts.size.toDouble())
            log.warn("reconciliation run {} found {} drift(s): {}", runId, drifts.size, drifts)
        }
        jdbc.sql("UPDATE reconciliation_run SET checked = :checked, drift_count = :drifts, finished_at = now() WHERE id = :id")
            .param("checked", checked)
            .param("drifts", drifts.size)
            .param("id", runId)
            .update()
        return checkNotNull(find(runId))
    }

    fun recent(limit: Int): List<ReconciliationRun> =
        jdbc.sql("SELECT * FROM reconciliation_run ORDER BY id DESC LIMIT :limit")
            .param("limit", limit)
            .query { rs, _ -> mapRun(rs) }
            .list()
            .map { it.copy(drifts = driftsOf(it.id)) }

    fun find(id: Long): ReconciliationRun? =
        jdbc.sql("SELECT * FROM reconciliation_run WHERE id = :id")
            .param("id", id)
            .query { rs, _ -> mapRun(rs) }
            .optional()
            .orElse(null)
            ?.let { it.copy(drifts = driftsOf(it.id)) }

    /**
     * 어긋난 것으로 보이는 캠페인·예산일. 한 문장이라 두 표를 같은 스냅숏에서 읽으므로 진행 중인 과금 때문에 잘못 잡히지 않는다.
     * 원장에는 있는데 budget_day 행이 없는 경우도 잡는다.
     */
    private fun budgetCandidates(from: LocalDate, to: LocalDate): List<BudgetKey> =
        jdbc.sql(
            """
            SELECT campaign_id, budget_date
            FROM budget_day b
            FULL JOIN (
                SELECT campaign_id, budget_date, SUM(amount_krw) AS ledger_krw,
                       COALESCE(-SUM(amount_krw) FILTER (WHERE entry_type = 'REVERSAL'), 0) AS reversed_krw
                FROM ledger_entry
                WHERE budget_date BETWEEN :from AND :to
                GROUP BY campaign_id, budget_date
            ) l USING (campaign_id, budget_date)
            WHERE budget_date BETWEEN :from AND :to
              AND (COALESCE(b.spent_krw, -1) <> COALESCE(l.ledger_krw, 0)
                   OR COALESCE(b.reversed_krw, 0) <> COALESCE(l.reversed_krw, 0))
            ORDER BY campaign_id, budget_date
            """,
        )
            .param("from", from)
            .param("to", to)
            .query { rs, _ -> BudgetKey(rs.getLong("campaign_id"), rs.getObject("budget_date", LocalDate::class.java)) }
            .list()

    /** 과금과 같은 행 잠금을 잡고 다시 확인한 뒤 고친다. */
    private fun reconcileBudget(runId: Long, key: BudgetKey): List<Drift> = transactions.execute {
        val budget = budgets.lock(key, limitIfAbsent = 0)
        val totals = ledger.sumByBudgetKey(key)
        val spentDrifted = budget.spentKrw != totals.spentKrw
        val reversedDrifted = budget.reversedKrw != totals.reversedKrw
        if (!spentDrifted && !reversedDrifted) return@execute emptyList()

        // 원장 합계가 한도를 넘는다면 과금 로직 자체가 틀린 것이다. 파생값을 덮어써 숨기지 않는다.
        val correctable = totals.spentKrw in 0..budget.limitKrw
        if (correctable) budgets.overwrite(key, totals)
        listOfNotNull(
            Drift(DriftKind.BUDGET_SPENT, key.campaignId, null, key.budgetDate, totals.spentKrw, budget.spentKrw, correctable)
                .takeIf { spentDrifted },
            Drift(DriftKind.BUDGET_REVERSED, key.campaignId, null, key.budgetDate, totals.reversedKrw, budget.reversedKrw, correctable)
                .takeIf { reversedDrifted },
        ).map { record(runId, it) }
    } ?: emptyList()

    private fun settlementDrifts(runId: Long): List<Drift> =
        jdbc.sql(
            """
            SELECT advertiser_id, settlement_date, COALESCE(l.ledger_krw, 0) AS ledger_krw, COALESCE(s.net_krw, 0) AS net_krw
            FROM settlement s
            FULL JOIN (
                SELECT advertiser_id, settlement_date, SUM(amount_krw) AS ledger_krw
                FROM ledger_entry
                WHERE settlement_date <= (SELECT closed_through FROM settlement_cursor)
                GROUP BY advertiser_id, settlement_date
            ) l USING (advertiser_id, settlement_date)
            WHERE COALESCE(l.ledger_krw, 0) <> COALESCE(s.net_krw, 0)
            ORDER BY settlement_date, advertiser_id
            """,
        )
            .query { rs, _ ->
                Drift(
                    DriftKind.SETTLEMENT_TOTAL, null, rs.getLong("advertiser_id"),
                    rs.getObject("settlement_date", LocalDate::class.java),
                    rs.getLong("ledger_krw"), rs.getLong("net_krw"), corrected = false,
                )
            }
            .list()
            .map { record(runId, it) }

    private fun record(runId: Long, drift: Drift): Drift {
        jdbc.sql(
            """
            INSERT INTO reconciliation_drift (run_id, kind, campaign_id, advertiser_id, target_date, ledger_krw, derived_krw, corrected)
            VALUES (:runId, :kind, :campaignId, :advertiserId, :targetDate, :ledgerKrw, :derivedKrw, :corrected)
            """,
        )
            .param("runId", runId)
            .param("kind", drift.kind.name)
            .param("campaignId", drift.campaignId, java.sql.Types.BIGINT)
            .param("advertiserId", drift.advertiserId, java.sql.Types.BIGINT)
            .param("targetDate", drift.targetDate)
            .param("ledgerKrw", drift.ledgerKrw)
            .param("derivedKrw", drift.derivedKrw)
            .param("corrected", drift.corrected)
            .update()
        return drift
    }

    private fun driftsOf(runId: Long): List<Drift> =
        jdbc.sql("SELECT * FROM reconciliation_drift WHERE run_id = :runId ORDER BY id")
            .param("runId", runId)
            .query { rs, _ ->
                Drift(
                    kind = DriftKind.valueOf(rs.getString("kind")),
                    campaignId = rs.getLong("campaign_id").takeUnless { rs.wasNull() },
                    advertiserId = rs.getLong("advertiser_id").takeUnless { rs.wasNull() },
                    targetDate = rs.getObject("target_date", LocalDate::class.java),
                    ledgerKrw = rs.getLong("ledger_krw"),
                    derivedKrw = rs.getLong("derived_krw"),
                    corrected = rs.getBoolean("corrected"),
                )
            }
            .list()

    private fun mapRun(rs: java.sql.ResultSet) = ReconciliationRun(
        id = rs.getLong("id"),
        fromDate = rs.getObject("from_date", LocalDate::class.java),
        toDate = rs.getObject("to_date", LocalDate::class.java),
        checked = rs.getInt("checked"),
        driftCount = rs.getInt("drift_count"),
        startedAt = rs.getObject("started_at", OffsetDateTime::class.java).toInstant(),
        finishedAt = rs.getObject("finished_at", OffsetDateTime::class.java)?.toInstant(),
    )
}
