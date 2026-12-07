package adledger.biller.invalidclick

import adledger.biller.ledger.ClickCharge
import adledger.biller.support.toOffset
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.stereotype.Repository

/** 무효 클릭 판정에 쓰는 클릭 속성. 원장에 새로 들어간 클릭만, 원장과 같은 트랜잭션에서 적는다. */
@Repository
class ClickTraceRepository(private val named: NamedParameterJdbcTemplate) {

    fun insertAll(clicks: List<ClickCharge>) {
        val traceable = clicks.filter { it.userId.isNotBlank() }
        if (traceable.isEmpty()) return
        named.batchUpdate(
            """
            INSERT INTO click_trace (event_id, campaign_id, user_id, device_type, occurred_at)
            VALUES (:eventId, :campaignId, :userId, :deviceType, :occurredAt)
            """,
            traceable.map {
                MapSqlParameterSource()
                    .addValue("eventId", it.eventId)
                    .addValue("campaignId", it.campaignId)
                    .addValue("userId", it.userId)
                    .addValue("deviceType", it.deviceType)
                    .addValue("occurredAt", it.occurredAt.toOffset())
            }.toTypedArray(),
        )
    }
}
