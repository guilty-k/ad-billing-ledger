package adledger.biller.ledger

import adledger.biller.support.toOffset
import org.springframework.jdbc.core.RowMapper
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Repository
import java.sql.Types
import java.time.LocalDate
import java.time.OffsetDateTime

@Repository
class LedgerRepository(
    private val jdbc: JdbcClient,
    private val named: NamedParameterJdbcTemplate,
) {
    fun findExistingKeys(keys: Collection<String>): Set<String> {
        if (keys.isEmpty()) return emptySet()
        return jdbc.sql("SELECT idempotency_key FROM ledger_entry WHERE idempotency_key IN (:keys)")
            .param("keys", keys)
            .query(String::class.java)
            .set()
            .filterNotNullTo(HashSet())
    }

    fun findByKey(key: String): LedgerEntry? =
        jdbc.sql("$SELECT WHERE idempotency_key = :key")
            .param("key", key)
            .query(MAPPER)
            .optional()
            .orElse(null)

    fun recent(campaignId: Long?, limit: Int): List<LedgerEntry> =
        jdbc.sql("$SELECT WHERE (CAST(:campaignId AS BIGINT) IS NULL OR campaign_id = :campaignId) ORDER BY id DESC LIMIT :limit")
            .param("campaignId", campaignId, Types.BIGINT)
            .param("limit", limit)
            .query(MAPPER)
            .list()

    /**
     * 원장에 행을 넣는다. 멱등 키가 이미 있으면 유니크 제약 위반으로 실패한다.
     * 호출 쪽은 잠금 아래에서 중복을 먼저 걸러 내므로 여기서 실패하면 잠금을 우회한 쓰기가 있었다는 뜻이고,
     * 트랜잭션 전체를 되돌린 뒤 다시 처리하게 둔다.
     */
    fun insertAll(entries: List<NewLedgerEntry>) {
        if (entries.isEmpty()) return
        named.batchUpdate(INSERT, entries.map(::params).toTypedArray())
    }

    fun insert(entry: NewLedgerEntry): Long =
        jdbc.sql("$INSERT RETURNING id")
            .paramSource(params(entry))
            .query(Long::class.java)
            .single()

    fun sumByBudgetKey(key: BudgetKey): BudgetTotals =
        jdbc.sql(
            """
            SELECT COALESCE(SUM(amount_krw), 0) AS spent,
                   COUNT(*) FILTER (WHERE entry_type = 'CHARGE') AS charged,
                   COUNT(*) FILTER (WHERE entry_type = 'UNBILLED') AS unbilled,
                   COALESCE(-SUM(amount_krw) FILTER (WHERE entry_type = 'REVERSAL'), 0) AS reversed
            FROM ledger_entry
            WHERE campaign_id = :campaignId AND budget_date = :budgetDate
            """,
        )
            .param("campaignId", key.campaignId)
            .param("budgetDate", key.budgetDate)
            .query { rs, _ -> BudgetTotals(rs.getLong("spent"), rs.getLong("charged"), rs.getLong("unbilled"), rs.getLong("reversed")) }
            .single()

    private fun params(entry: NewLedgerEntry) = MapSqlParameterSource()
        .addValue("idempotencyKey", entry.idempotencyKey)
        .addValue("entryType", entry.type.name)
        .addValue("eventId", entry.eventId)
        .addValue("campaignId", entry.campaignId)
        .addValue("advertiserId", entry.advertiserId)
        .addValue("amountKrw", entry.amountKrw)
        .addValue("reason", entry.reason, Types.VARCHAR)
        .addValue("budgetDate", entry.budgetDate)
        .addValue("settlementDate", entry.settlementDate)
        .addValue("occurredAt", entry.occurredAt.toOffset())
        .addValue("reversesEntryId", entry.reversesEntryId, Types.BIGINT)
        .addValue("sourcePartition", entry.partition, Types.INTEGER)
        .addValue("sourceOffset", entry.offset, Types.BIGINT)

    companion object {
        private const val SELECT = """
            SELECT id, idempotency_key, entry_type, event_id, campaign_id, advertiser_id, amount_krw, reason,
                   budget_date, settlement_date, occurred_at, recorded_at, reverses_entry_id
            FROM ledger_entry
        """

        private const val INSERT = """
            INSERT INTO ledger_entry (idempotency_key, entry_type, event_id, campaign_id, advertiser_id, amount_krw,
                                      reason, budget_date, settlement_date, occurred_at, reverses_entry_id,
                                      source_partition, source_offset)
            VALUES (:idempotencyKey, :entryType, :eventId, :campaignId, :advertiserId, :amountKrw,
                    :reason, :budgetDate, :settlementDate, :occurredAt, :reversesEntryId,
                    :sourcePartition, :sourceOffset)
        """

        private val MAPPER = RowMapper { rs, _ ->
            LedgerEntry(
                id = rs.getLong("id"),
                idempotencyKey = rs.getString("idempotency_key"),
                type = EntryType.valueOf(rs.getString("entry_type")),
                eventId = rs.getString("event_id"),
                campaignId = rs.getLong("campaign_id"),
                advertiserId = rs.getLong("advertiser_id"),
                amountKrw = rs.getLong("amount_krw"),
                reason = rs.getString("reason"),
                budgetDate = rs.getObject("budget_date", LocalDate::class.java),
                settlementDate = rs.getObject("settlement_date", LocalDate::class.java),
                occurredAt = rs.getObject("occurred_at", OffsetDateTime::class.java).toInstant(),
                recordedAt = rs.getObject("recorded_at", OffsetDateTime::class.java).toInstant(),
                reversesEntryId = rs.getLong("reverses_entry_id").takeUnless { rs.wasNull() },
            )
        }
    }
}

data class BudgetTotals(val spentKrw: Long, val chargedClicks: Long, val unbilledClicks: Long, val reversedKrw: Long)
