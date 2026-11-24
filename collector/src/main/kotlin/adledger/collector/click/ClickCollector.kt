package adledger.collector.click

import adledger.collector.budget.BudgetCounters
import adledger.collector.budget.Reservation
import adledger.collector.support.CollectorProperties
import adledger.collector.support.toDate
import adledger.contracts.Topics
import adledger.contracts.collector.v1.ClickToken
import adledger.contracts.events.v1.ClickEvent
import io.micrometer.core.instrument.MeterRegistry
import org.apache.kafka.clients.producer.ProducerRecord
import org.slf4j.LoggerFactory
import org.springframework.dao.DataAccessException
import org.springframework.kafka.core.KafkaTemplate
import org.springframework.stereotype.Service
import java.time.Clock
import java.time.Instant
import java.util.concurrent.TimeUnit

sealed interface ClickResult {
    /** Kafka에 실렸다. 랜딩 페이지로 보낸다. */
    data class Accepted(val landingUrl: String) : ClickResult

    /** 토큰이 만료됐다. 과금하지 않고 랜딩 페이지로만 보낸다. */
    data class Expired(val landingUrl: String) : ClickResult

    /** 서명이 맞지 않거나 형식이 틀렸다. */
    data object Invalid : ClickResult

    /** 브로커에 싣지 못했다. 클라이언트가 같은 URL로 다시 시도하면 된다. */
    data object Unavailable : ClickResult
}

/**
 * 클릭을 받아 Kafka에 싣는다.
 *
 * - event_id는 노출 ID에서 결정적으로 만든다. 같은 클릭 URL이 몇 번 호출되든 같은 키가 나가고, 원장이 한 번만 과금한다.
 * - 브로커가 받았다고 답한 뒤에만 성공으로 응답한다. 과금 대상 이벤트를 "보냈을 것"이라고 가정하지 않는다.
 * - Redis 소진 카운터는 서빙을 위한 근삿값이다. Redis에 닿지 못해도 클릭은 받는다(과금 정합성은 원장이 지킨다).
 */
@Service
class ClickCollector(
    private val tokens: ClickTokenCodec,
    private val counters: BudgetCounters,
    private val kafka: KafkaTemplate<String, ByteArray>,
    private val properties: CollectorProperties,
    private val clock: Clock,
    private val meters: MeterRegistry,
) {
    private val log = LoggerFactory.getLogger(javaClass)

    fun collect(encodedToken: String, userAgent: String? = null): ClickResult {
        val token = tokens.decode(encodedToken) ?: return counted(ClickResult.Invalid)
        val now = clock.instant()
        if (!now.isBefore(Instant.ofEpochMilli(token.expiresAtMs))) return counted(ClickResult.Expired(token.landingUrl))

        val eventId = eventIdOf(token)
        val today = now.toDate(properties.zone)
        val reservation = try {
            counters.reserveClick(token.campaignId, today, eventId, token.priceKrw)
        } catch (e: DataAccessException) {
            meters.counter("adledger.budget.reserve.failures").increment()
            null
        }

        val event = ClickEvent.newBuilder()
            .setEventId(eventId)
            .setImpressionId(token.impressionId)
            .setCampaignId(token.campaignId)
            .setAdvertiserId(token.advertiserId)
            .setUserId(token.userId)
            .setPriceKrw(token.priceKrw)
            .setOccurredAtMs(now.toEpochMilli())
            .setPlacementId(token.placementId)
            .setDeviceType(deviceTypeOf(userAgent))
            .build()
        val record = ProducerRecord(Topics.CLICK, token.campaignId.toString(), event.toByteArray())
        record.headers().add(Topics.HEADER_MESSAGE_TYPE, ClickEvent.getDescriptor().fullName.toByteArray())

        try {
            kafka.send(record).get(properties.click.publishTimeout.toMillis(), TimeUnit.MILLISECONDS)
        } catch (e: Exception) {
            if (e is InterruptedException) Thread.currentThread().interrupt()
            log.warn("click publish failed for {}: {}", eventId, e.toString())
            // 이번 요청이 올린 카운터만 되돌린다. 재시도가 오면 다시 예약한다.
            if (reservation == Reservation.RESERVED) {
                runCatching { counters.releaseClick(token.campaignId, today, eventId, token.priceKrw) }
            }
            return counted(ClickResult.Unavailable)
        }
        return counted(ClickResult.Accepted(token.landingUrl))
    }

    private fun counted(result: ClickResult): ClickResult {
        meters.counter("adledger.click", "result", result.javaClass.simpleName.lowercase()).increment()
        return result
    }

    companion object {
        fun eventIdOf(token: ClickToken): String = "clk_${token.impressionId}"

        /** User-Agent로 기기 종류를 거칠게 나눈다. 분석용 참고값이고 과금 판단에는 쓰지 않는다. */
        fun deviceTypeOf(userAgent: String?): String = when {
            userAgent.isNullOrBlank() -> "unknown"
            MOBILE.containsMatchIn(userAgent) -> "mobile"
            else -> "desktop"
        }

        private val MOBILE = Regex("Mobi|Android|iPhone|iPad", RegexOption.IGNORE_CASE)
    }
}
