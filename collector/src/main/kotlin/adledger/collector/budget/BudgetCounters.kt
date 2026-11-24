package adledger.collector.budget

import org.springframework.core.io.ClassPathResource
import org.springframework.data.redis.core.StringRedisTemplate
import org.springframework.data.redis.core.script.RedisScript
import org.springframework.stereotype.Component
import java.time.Duration
import java.time.LocalDate
import java.time.format.DateTimeFormatter

enum class Reservation {
    /** 이번 요청이 소진 카운터를 올렸다. */
    RESERVED,

    /** 이미 센 클릭이다. 카운터는 그대로다. */
    DUPLICATE,
}

/**
 * Redis에 두는 빠른 카운터. 서빙 판단용 근삿값이고, 정확한 과금 한도는 biller의 원장이 지킨다.
 *
 * 확인과 증가를 Lua 스크립트 하나로 실행해 collector 인스턴스가 여러 개여도 경합하지 않는다.
 * 키에 `{캠페인 ID}` 해시 태그를 넣어, 스크립트가 건드리는 키들이 Redis Cluster에서도 같은 슬롯에 놓이게 했다.
 */
@Component
class BudgetCounters(private val redis: StringRedisTemplate) {
    private val reserveClick = script("redis/reserve_click.lua")
    private val releaseClick = script("redis/release_click.lua")
    private val tryImpression = script("redis/try_impression.lua")

    /** 클릭 금액을 소진 카운터에 더한다. 같은 [eventId]는 한 번만 센다. */
    fun reserveClick(campaignId: Long, date: LocalDate, eventId: String, priceKrw: Long): Reservation {
        val spent = redis.execute(
            reserveClick,
            listOf(spendKey(campaignId, date), clickKey(campaignId, eventId)),
            priceKrw.toString(), CLICK_MARK_TTL.seconds.toString(), COUNTER_TTL.seconds.toString(),
        )
        return if (spent == -1L) Reservation.DUPLICATE else Reservation.RESERVED
    }

    /** 발행에 실패한 클릭의 예약을 되돌린다. */
    fun releaseClick(campaignId: Long, date: LocalDate, eventId: String, priceKrw: Long) {
        redis.execute(releaseClick, listOf(spendKey(campaignId, date), clickKey(campaignId, eventId)), priceKrw.toString())
    }

    /** 유저에게 이 캠페인을 한 번 더 보여 줘도 되면 횟수를 올리고 true를 돌려준다. */
    fun tryImpression(campaignId: Long, date: LocalDate, userId: String, capPerDay: Int): Boolean =
        redis.execute(
            tryImpression,
            listOf(frequencyKey(campaignId, date, userId)),
            capPerDay.toString(), COUNTER_TTL.seconds.toString(),
        ) == 1L

    /** 여러 캠페인의 소진액을 한 번에 읽는다. 값이 없으면 0. */
    fun spent(campaignIds: List<Long>, date: LocalDate): Map<Long, Long> {
        if (campaignIds.isEmpty()) return emptyMap()
        val values = redis.opsForValue().multiGet(campaignIds.map { spendKey(it, date) }).orEmpty()
        return campaignIds.withIndex().associate { (index, id) -> id to (values.getOrNull(index)?.toLongOrNull() ?: 0L) }
    }

    private fun script(path: String): RedisScript<Long> = RedisScript.of(ClassPathResource(path), Long::class.java)

    companion object {
        /** 하루짜리 카운터를 날짜가 바뀐 뒤에도 잠시 남겨 둔다. */
        private val COUNTER_TTL: Duration = Duration.ofDays(2)

        /** 클릭 표식은 토큰 유효 시간보다 길게 둔다. */
        private val CLICK_MARK_TTL: Duration = Duration.ofHours(2)
        private val DATE: DateTimeFormatter = DateTimeFormatter.BASIC_ISO_DATE

        fun spendKey(campaignId: Long, date: LocalDate) = "spend:{$campaignId}:${DATE.format(date)}"
        fun clickKey(campaignId: Long, eventId: String) = "clk:{$campaignId}:$eventId"
        fun frequencyKey(campaignId: Long, date: LocalDate, userId: String) = "fcap:{$campaignId}:${DATE.format(date)}:$userId"
    }
}
