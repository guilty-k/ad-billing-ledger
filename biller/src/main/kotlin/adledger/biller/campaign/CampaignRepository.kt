package adledger.biller.campaign

import adledger.biller.support.toOffset
import org.springframework.jdbc.core.RowMapper
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Repository
import java.sql.Types
import java.time.Instant
import java.time.OffsetDateTime

enum class PacingMode { EVEN, ASAP }

enum class CampaignStatus { ACTIVE, PAUSED }

data class Advertiser(val id: Long, val name: String)

data class Campaign(
    val id: Long,
    val advertiserId: Long,
    val name: String,
    val cpcKrw: Long,
    val dailyBudgetKrw: Long,
    val frequencyCapPerDay: Int,
    val pacingMode: PacingMode,
    val landingUrl: String,
    val status: CampaignStatus,
    val startAt: Instant,
    val endAt: Instant,
)

data class NewCampaign(
    val advertiserId: Long,
    val name: String,
    val cpcKrw: Long,
    val dailyBudgetKrw: Long,
    val frequencyCapPerDay: Int,
    val pacingMode: PacingMode,
    val landingUrl: String,
    val startAt: Instant,
    val endAt: Instant,
)

/** 과금 판단에 필요한 최소 정보. */
data class CampaignBilling(val advertiserId: Long, val dailyBudgetKrw: Long)

@Repository
class CampaignRepository(private val jdbc: JdbcClient) {

    fun createAdvertiser(name: String): Advertiser =
        jdbc.sql("INSERT INTO advertiser (name) VALUES (:name) RETURNING id, name")
            .param("name", name)
            .query { rs, _ -> Advertiser(rs.getLong("id"), rs.getString("name")) }
            .single()

    fun advertiserExists(id: Long): Boolean =
        jdbc.sql("SELECT EXISTS (SELECT 1 FROM advertiser WHERE id = :id)")
            .param("id", id)
            .query(Boolean::class.java)
            .single()

    fun create(campaign: NewCampaign): Campaign =
        jdbc.sql(
            """
            INSERT INTO campaign (advertiser_id, name, cpc_krw, daily_budget_krw, frequency_cap_per_day,
                                  pacing_mode, landing_url, start_at, end_at)
            VALUES (:advertiserId, :name, :cpc, :dailyBudget, :frequencyCap, :pacingMode, :landingUrl, :startAt, :endAt)
            RETURNING *
            """,
        )
            .param("advertiserId", campaign.advertiserId)
            .param("name", campaign.name)
            .param("cpc", campaign.cpcKrw)
            .param("dailyBudget", campaign.dailyBudgetKrw)
            .param("frequencyCap", campaign.frequencyCapPerDay)
            .param("pacingMode", campaign.pacingMode.name)
            .param("landingUrl", campaign.landingUrl)
            .param("startAt", campaign.startAt.toOffset())
            .param("endAt", campaign.endAt.toOffset())
            .query(MAPPER)
            .single()

    fun find(id: Long): Campaign? =
        jdbc.sql("SELECT * FROM campaign WHERE id = :id").param("id", id).query(MAPPER).optional().orElse(null)

    /** 캠페인 행을 잠그고 읽는다. 예산·상태 변경을 한 줄로 세운다. */
    fun lock(id: Long): Campaign? =
        jdbc.sql("SELECT * FROM campaign WHERE id = :id FOR UPDATE").param("id", id).query(MAPPER).optional().orElse(null)

    fun update(id: Long, dailyBudgetKrw: Long?, status: CampaignStatus?): Campaign =
        jdbc.sql(
            """
            UPDATE campaign
            SET daily_budget_krw = COALESCE(:dailyBudget, daily_budget_krw),
                status = COALESCE(:status, status),
                updated_at = now()
            WHERE id = :id
            RETURNING *
            """,
        )
            .param("dailyBudget", dailyBudgetKrw, Types.BIGINT)
            .param("status", status?.name, Types.VARCHAR)
            .param("id", id)
            .query(MAPPER)
            .single()

    fun billingInfo(ids: Collection<Long>): Map<Long, CampaignBilling> {
        if (ids.isEmpty()) return emptyMap()
        return jdbc.sql("SELECT id, advertiser_id, daily_budget_krw FROM campaign WHERE id IN (:ids)")
            .param("ids", ids)
            .query { rs, _ -> rs.getLong("id") to CampaignBilling(rs.getLong("advertiser_id"), rs.getLong("daily_budget_krw")) }
            .list()
            .toMap()
    }

    companion object {
        private val MAPPER = RowMapper { rs, _ ->
            Campaign(
                id = rs.getLong("id"),
                advertiserId = rs.getLong("advertiser_id"),
                name = rs.getString("name"),
                cpcKrw = rs.getLong("cpc_krw"),
                dailyBudgetKrw = rs.getLong("daily_budget_krw"),
                frequencyCapPerDay = rs.getInt("frequency_cap_per_day"),
                pacingMode = PacingMode.valueOf(rs.getString("pacing_mode")),
                landingUrl = rs.getString("landing_url"),
                status = CampaignStatus.valueOf(rs.getString("status")),
                startAt = rs.getObject("start_at", OffsetDateTime::class.java).toInstant(),
                endAt = rs.getObject("end_at", OffsetDateTime::class.java).toInstant(),
            )
        }
    }
}
