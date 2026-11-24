package adledger.biller.settlement

import adledger.biller.support.BillingCalendar
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.time.Instant
import java.time.LocalDate
import java.time.OffsetDateTime

data class Settlement(
    val advertiserId: Long,
    val settlementDate: LocalDate,
    val chargeKrw: Long,
    val reversalKrw: Long,
    val netKrw: Long,
    val chargedClicks: Long,
    val unbilledClicks: Long,
    val reversedClicks: Long,
    val lateEntries: Long,
    val closedAt: Instant,
)

data class CloseResult(val closedThrough: LocalDate, val settlements: List<Settlement>)

class SettlementNotClosableException(message: String) : RuntimeException(message)

/**
 * 정산 마감. 마감된 날짜의 합계는 그 뒤로 바뀌지 않는다.
 * 마감 뒤에 도착한 클릭·취소는 원장에 발생일 그대로 남기되, 정산 귀속일을 다음 열린 날짜로 잡아 조정 항목으로 넘긴다.
 */
@Service
class SettlementService(
    private val jdbc: JdbcClient,
    private val cursor: SettlementCursor,
    private val calendar: BillingCalendar,
) {
    /** [through]까지 마감한다. 이미 마감된 날짜면 아무것도 하지 않는다. */
    @Transactional
    fun closeThrough(through: LocalDate): CloseResult {
        if (!through.isBefore(calendar.today())) {
            throw SettlementNotClosableException("지난 날짜만 마감할 수 있다: $through (오늘 ${calendar.today()})")
        }
        // 진행 중인 원장 쓰기가 끝날 때까지 기다리고, 이후의 쓰기는 이 트랜잭션이 끝날 때까지 기다리게 한다.
        val closedThrough = cursor.closedThroughExclusive()
        if (!through.isAfter(closedThrough)) return CloseResult(closedThrough, emptyList())

        val settlements = jdbc.sql(
            """
            INSERT INTO settlement (advertiser_id, settlement_date, charge_krw, reversal_krw, net_krw,
                                    charged_clicks, unbilled_clicks, reversed_clicks, late_entries)
            SELECT advertiser_id,
                   settlement_date,
                   COALESCE(SUM(amount_krw) FILTER (WHERE entry_type = 'CHARGE'), 0),
                   COALESCE(SUM(amount_krw) FILTER (WHERE entry_type = 'REVERSAL'), 0),
                   COALESCE(SUM(amount_krw), 0),
                   COUNT(*) FILTER (WHERE entry_type = 'CHARGE'),
                   COUNT(*) FILTER (WHERE entry_type = 'UNBILLED'),
                   COUNT(*) FILTER (WHERE entry_type = 'REVERSAL'),
                   COUNT(*) FILTER (WHERE budget_date < settlement_date)
            FROM ledger_entry
            WHERE settlement_date > :closedThrough AND settlement_date <= :through
            GROUP BY advertiser_id, settlement_date
            ORDER BY settlement_date, advertiser_id
            RETURNING *
            """,
        )
            .param("closedThrough", closedThrough)
            .param("through", through)
            .query(MAPPER)
            .list()

        cursor.advance(through)
        return CloseResult(through, settlements)
    }

    fun list(date: LocalDate?): List<Settlement> =
        jdbc.sql(
            """
            SELECT * FROM settlement
            WHERE CAST(:date AS DATE) IS NULL OR settlement_date = :date
            ORDER BY settlement_date DESC, advertiser_id
            LIMIT 200
            """,
        )
            .param("date", date, java.sql.Types.DATE)
            .query(MAPPER)
            .list()

    fun closedThrough(): LocalDate = cursor.closedThrough()

    companion object {
        private val MAPPER = org.springframework.jdbc.core.RowMapper { rs, _ ->
            Settlement(
                advertiserId = rs.getLong("advertiser_id"),
                settlementDate = rs.getObject("settlement_date", LocalDate::class.java),
                chargeKrw = rs.getLong("charge_krw"),
                reversalKrw = rs.getLong("reversal_krw"),
                netKrw = rs.getLong("net_krw"),
                chargedClicks = rs.getLong("charged_clicks"),
                unbilledClicks = rs.getLong("unbilled_clicks"),
                reversedClicks = rs.getLong("reversed_clicks"),
                lateEntries = rs.getLong("late_entries"),
                closedAt = rs.getObject("closed_at", OffsetDateTime::class.java).toInstant(),
            )
        }
    }
}
