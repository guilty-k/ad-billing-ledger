package adledger.collector.serving

import adledger.collector.budget.BudgetCounters
import adledger.collector.budget.SpendView
import adledger.collector.campaign.CampaignCatalog
import adledger.collector.campaign.ServingCampaign
import adledger.collector.click.ClickTokenCodec
import adledger.collector.support.CollectorProperties
import adledger.collector.support.toDate
import adledger.contracts.Topics
import adledger.contracts.collector.v1.ClickToken
import adledger.contracts.events.v1.ImpressionEvent
import io.micrometer.core.instrument.MeterRegistry
import org.slf4j.LoggerFactory
import org.springframework.dao.DataAccessException
import org.springframework.kafka.core.KafkaTemplate
import org.springframework.stereotype.Service
import java.time.Clock
import java.util.UUID

data class ServedAd(
    val impressionId: String,
    val campaignId: Long,
    val title: String,
    val priceKrw: Long,
    val clickToken: String,
)

enum class NoFill {
    /** 캠페인 스냅숏이나 소진액 복사본이 없거나 낡았다. 모르는 채로 서빙하지 않는다. */
    NOT_READY,

    /** 예산·Pacing·Frequency Cap을 통과한 캠페인이 없다. */
    NO_ELIGIBLE_CAMPAIGN,
}

sealed interface ServeResult {
    data class Filled(val ad: ServedAd) : ServeResult
    data class Empty(val reason: NoFill) : ServeResult
}

/**
 * 광고 하나를 고른다.
 *
 * 요청 경로에서 하는 일: 메모리의 스냅숏과 소진액 복사본으로 후보를 거르고(네트워크 호출 없음),
 * 고른 캠페인에 Frequency Cap이 있으면 Redis 호출 한 번, 노출 이벤트는 기다리지 않고 Kafka에 넘긴다.
 * 선택 기준은 단가가 높은 순서다. 경매와 타게팅은 이 작품의 범위 밖이다.
 */
@Service
class AdServer(
    private val catalog: CampaignCatalog,
    private val spend: SpendView,
    private val counters: BudgetCounters,
    private val tokens: ClickTokenCodec,
    private val kafka: KafkaTemplate<String, ByteArray>,
    private val properties: CollectorProperties,
    private val clock: Clock,
    private val meters: MeterRegistry,
) {
    private val log = LoggerFactory.getLogger(javaClass)

    fun serve(placementId: String, userId: String): ServeResult {
        val now = clock.instant()
        val today = now.toDate(properties.zone)
        val snapshot = catalog.fresh() ?: return empty(NoFill.NOT_READY)

        val candidates = ArrayList<ServingCampaign>()
        for (campaign in snapshot.campaigns) {
            if (!campaign.isRunningAt(now)) continue
            val spent = spend.spentToday(campaign, snapshot, now) ?: return empty(NoFill.NOT_READY)
            if (spent + campaign.cpcKrw > campaign.dailyBudgetKrw) continue
            if (!PacingPolicy.allows(campaign, spent, now, properties.zone)) continue
            candidates += campaign
        }
        candidates.sortWith(compareByDescending<ServingCampaign> { it.cpcKrw }.thenBy { it.id })

        for (campaign in candidates) {
            if (campaign.frequencyCapPerDay > 0) {
                val underCap = try {
                    counters.tryImpression(campaign.id, today, userId, campaign.frequencyCapPerDay)
                } catch (e: DataAccessException) {
                    return empty(NoFill.NOT_READY)
                }
                if (!underCap) continue
            }
            return ServeResult.Filled(impression(campaign, placementId, userId))
        }
        return empty(NoFill.NO_ELIGIBLE_CAMPAIGN)
    }

    private fun impression(campaign: ServingCampaign, placementId: String, userId: String): ServedAd {
        val now = clock.instant()
        val impressionId = UUID.randomUUID().toString()
        val token = ClickToken.newBuilder()
            .setImpressionId(impressionId)
            .setCampaignId(campaign.id)
            .setAdvertiserId(campaign.advertiserId)
            .setUserId(userId)
            .setPlacementId(placementId)
            .setPriceKrw(campaign.cpcKrw)
            .setIssuedAtMs(now.toEpochMilli())
            .setExpiresAtMs(now.plus(properties.clickToken.ttl).toEpochMilli())
            .setLandingUrl(campaign.landingUrl)
            .build()

        val event = ImpressionEvent.newBuilder()
            .setImpressionId(impressionId)
            .setCampaignId(campaign.id)
            .setAdvertiserId(campaign.advertiserId)
            .setUserId(userId)
            .setPlacementId(placementId)
            .setPriceKrw(campaign.cpcKrw)
            .setOccurredAtMs(now.toEpochMilli())
            .build()
        // 노출은 과금 대상이 아니다. 응답을 늦추지 않도록 ack를 기다리지 않는다.
        try {
            kafka.send(Topics.IMPRESSION, campaign.id.toString(), event.toByteArray()).whenComplete { _, error ->
                if (error != null) meters.counter("adledger.impressions.publish.failures").increment()
            }
        } catch (e: RuntimeException) {
            meters.counter("adledger.impressions.publish.failures").increment()
            log.debug("impression publish failed", e)
        }

        meters.counter("adledger.serve", "result", "filled").increment()
        return ServedAd(impressionId, campaign.id, campaign.name, campaign.cpcKrw, tokens.encode(token))
    }

    private fun empty(reason: NoFill): ServeResult {
        meters.counter("adledger.serve", "result", reason.name.lowercase()).increment()
        return ServeResult.Empty(reason)
    }
}
