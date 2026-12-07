package adledger.biller.invalidclick

import adledger.biller.ledger.ReversalResult
import adledger.biller.ledger.ReversalService
import adledger.biller.settlement.SettlementCursor
import adledger.biller.support.BillerProperties
import adledger.biller.support.BillingCalendar
import adledger.biller.support.toOffset
import io.micrometer.core.instrument.MeterRegistry
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Service
import org.springframework.transaction.support.TransactionTemplate
import java.time.Instant
import java.time.OffsetDateTime

data class InvalidClickRun(
    /** 새로 본 클릭이 없으면 실행을 기록하지 않고 id가 비어 있다. */
    val id: Long?,
    val rule: String,
    val windowSeconds: Long,
    val fromTraceId: Long,
    val toTraceId: Long,
    val scanned: Long,
    val flagged: Long,
    val reversed: Long,
    val reversedKrw: Long,
    val startedAt: Instant,
)

/**
 * 무효 클릭을 규칙으로 찾아 과금을 취소한다.
 *
 * 규칙(RAPID_REPEAT): 같은 캠페인·같은 사용자의 클릭을 발생 시각순으로 놓았을 때 직전 클릭과의 간격이
 * 창 이내인 클릭은 무효다. 연속으로 반복된 클릭 가운데 첫 건만 과금으로 남는다.
 *
 * 보장하는 것
 * 1. 판정은 발생 시각만 쓴다. 클릭이 어떤 순서로 도착해도 결과가 같다. 늦게 도착한 클릭은 간격을 줄이기만 하므로
 *    무효였던 클릭이 유효로 바뀌지 않는다(취소를 되돌릴 일이 없다).
 * 2. 커밋된 클릭은 빠짐없이 한 번은 스캔 범위에 들어간다.
 * 3. 실행이 중간에 죽거나 여러 번 돌아도 과금 1건은 한 번만 취소된다.
 *
 * 방법
 * - 스캔 범위는 click_trace.id로 자른다. 시퀀스 번호는 커밋 순서와 다를 수 있어서, 상한을 읽기 전에 정산 커서를
 *   배타 잠금으로 잡는다. 원장에 쓰는 트랜잭션은 모두 그 행을 공유 잠금으로 쥐고 있으므로, 배타 잠금을 얻었다면
 *   진행 중인 쓰기가 없고 상한 이하의 번호는 전부 커밋돼 보인다.
 * - 새로 들어온 클릭이 속한 (캠페인, 사용자) 쌍만 다시 본다. 새 클릭의 앞뒤 창 범위까지 읽으면 새 클릭 때문에
 *   판정이 바뀔 수 있는 클릭이 모두 들어온다.
 * - 취소는 건마다 ReversalService의 트랜잭션으로 한다. 여러 예산 행을 한 트랜잭션에서 잡지 않으므로 과금 배치와
 *   교착이 생기지 않는다. 커서는 취소가 다 끝난 뒤에 옮긴다. 그 전에 죽으면 같은 범위를 다시 보고, 취소가 멱등이라 결과는 같다.
 */
@Service
class InvalidClickService(
    private val jdbc: JdbcClient,
    private val settlementCursor: SettlementCursor,
    private val reversals: ReversalService,
    private val properties: BillerProperties,
    private val calendar: BillingCalendar,
    private val transactions: TransactionTemplate,
    private val meters: MeterRegistry,
) {
    fun scan(): InvalidClickRun {
        val startedAt = calendar.now()
        val windowSeconds = properties.invalidClicks.window.toSeconds()
        val after = jdbc.sql("SELECT last_trace_id FROM invalid_click_cursor").query(Long::class.java).single()
        val upTo = committedHighWaterMark()

        val scanned = jdbc.sql("SELECT COUNT(*) FROM click_trace WHERE id > :after AND id <= :upTo")
            .param("after", after)
            .param("upTo", upTo)
            .query(Long::class.java)
            .single()
        if (scanned == 0L) {
            return InvalidClickRun(null, RULE, windowSeconds, after, after, 0, 0, 0, 0, startedAt)
        }

        val flagged = findInvalidCharges(after, upTo, windowSeconds)
        var reversed = 0L
        var reversedKrw = 0L
        for (eventId in flagged) {
            val result = reversals.reverse(eventId, REASON)
            if (result is ReversalResult.Reversed) {
                reversed++
                reversedKrw += -result.entry.amountKrw
            }
        }

        val id = checkNotNull(
            transactions.execute {
                jdbc.sql("UPDATE invalid_click_cursor SET last_trace_id = GREATEST(last_trace_id, :upTo)")
                    .param("upTo", upTo)
                    .update()
                jdbc.sql(
                    """
                    INSERT INTO invalid_click_run (rule, window_seconds, from_trace_id, to_trace_id, scanned, flagged,
                                                   reversed, reversed_krw, started_at)
                    VALUES (:rule, :window, :after, :upTo, :scanned, :flagged, :reversed, :reversedKrw, :startedAt)
                    RETURNING id
                    """,
                )
                    .param("rule", RULE)
                    .param("window", windowSeconds)
                    .param("after", after)
                    .param("upTo", upTo)
                    .param("scanned", scanned)
                    .param("flagged", flagged.size)
                    .param("reversed", reversed)
                    .param("reversedKrw", reversedKrw)
                    .param("startedAt", startedAt.toOffset())
                    .query(Long::class.java)
                    .single()
            },
        )

        if (reversed > 0) {
            meters.counter("adledger.invalid_clicks.reversed", "rule", RULE).increment(reversed.toDouble())
            meters.counter("adledger.invalid_clicks.reversed.krw", "rule", RULE).increment(reversedKrw.toDouble())
        }
        return InvalidClickRun(id, RULE, windowSeconds, after, upTo, scanned, flagged.size.toLong(), reversed, reversedKrw, startedAt)
    }

    fun recent(limit: Int): List<InvalidClickRun> =
        jdbc.sql(
            """
            SELECT id, rule, window_seconds, from_trace_id, to_trace_id, scanned, flagged, reversed, reversed_krw, started_at
            FROM invalid_click_run ORDER BY id DESC LIMIT :limit
            """,
        )
            .param("limit", limit)
            .query { rs, _ ->
                InvalidClickRun(
                    id = rs.getLong("id"),
                    rule = rs.getString("rule"),
                    windowSeconds = rs.getLong("window_seconds"),
                    fromTraceId = rs.getLong("from_trace_id"),
                    toTraceId = rs.getLong("to_trace_id"),
                    scanned = rs.getLong("scanned"),
                    flagged = rs.getLong("flagged"),
                    reversed = rs.getLong("reversed"),
                    reversedKrw = rs.getLong("reversed_krw"),
                    startedAt = rs.getObject("started_at", OffsetDateTime::class.java).toInstant(),
                )
            }
            .list()

    /**
     * 보존 기간이 지난 판정 재료를 지운다. 지운 행 수를 돌려준다.
     * 스캔 커서보다 뒤에 있는 행은 오래됐어도 남긴다. 컨슈머가 밀려 늦게 들어온 클릭이 판정도 받지 못하고 사라지면 안 된다.
     * 원장은 건드리지 않으므로 지운 뒤에도 과금·취소 기록과 정산 증명은 그대로다.
     */
    fun purgeExpiredTraces(): Int =
        jdbc.sql(
            """
            DELETE FROM click_trace
            WHERE occurred_at < :cutoff
              AND id <= (SELECT last_trace_id FROM invalid_click_cursor)
            """,
        )
            .param("cutoff", calendar.now().minus(properties.invalidClicks.retention).toOffset())
            .update()

    /** 이 번호 이하의 click_trace 행은 모두 커밋돼 있다. */
    private fun committedHighWaterMark(): Long = checkNotNull(
        transactions.execute {
            settlementCursor.closedThroughExclusive()
            jdbc.sql("SELECT COALESCE(MAX(id), 0) FROM click_trace").query(Long::class.java).single()
        },
    )

    /** 무효로 판정된 클릭 가운데 과금이 살아 있는 것의 event_id. */
    private fun findInvalidCharges(after: Long, upTo: Long, windowSeconds: Long): List<String> =
        jdbc.sql(
            """
            WITH touched AS (
                SELECT campaign_id, user_id, MIN(occurred_at) AS first_at, MAX(occurred_at) AS last_at
                FROM click_trace
                WHERE id > :after AND id <= :upTo
                GROUP BY campaign_id, user_id
            ), ranked AS (
                SELECT t.event_id, t.occurred_at,
                       LAG(t.occurred_at) OVER (
                           PARTITION BY t.campaign_id, t.user_id ORDER BY t.occurred_at, t.event_id
                       ) AS previous_at
                FROM click_trace t
                JOIN touched x USING (campaign_id, user_id)
                WHERE t.id <= :upTo
                  AND t.occurred_at >= x.first_at - make_interval(secs => :window)
                  AND t.occurred_at <= x.last_at + make_interval(secs => :window)
            )
            SELECT r.event_id
            FROM ranked r
            JOIN ledger_entry c ON c.idempotency_key = 'click:' || r.event_id AND c.entry_type = 'CHARGE'
            WHERE r.previous_at IS NOT NULL
              AND r.occurred_at - r.previous_at <= make_interval(secs => :window)
              AND NOT EXISTS (SELECT 1 FROM ledger_entry v WHERE v.reverses_entry_id = c.id)
            ORDER BY r.occurred_at, r.event_id
            """,
        )
            .param("after", after)
            .param("upTo", upTo)
            .param("window", windowSeconds)
            .query { rs, _ -> rs.getString("event_id") }
            .list()

    companion object {
        const val RULE = "RAPID_REPEAT"
        const val REASON = "INVALID_RAPID_REPEAT"
    }
}
