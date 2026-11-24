package adledger.collector.serving

import adledger.collector.campaign.Pacing
import adledger.collector.campaign.ServingCampaign
import java.time.Duration
import java.time.Instant
import java.time.ZoneId

/**
 * 예산을 하루에 걸쳐 고르게 쓰게 하는 규칙.
 *
 * 그날의 집행 구간(자정~자정과 캠페인 기간이 겹치는 부분)에 걸쳐 예산이 일정한 속도로 "쌓인다"고 본다.
 * 지금까지 쌓인 금액에 약간의 여유를 더한 만큼만 쓸 수 있다. 소진이 앞서가면 따라잡을 때까지 서빙을 쉰다.
 */
object PacingPolicy {

    fun allows(campaign: ServingCampaign, spentKrw: Long, now: Instant, zone: ZoneId): Boolean = when (campaign.pacing) {
        Pacing.ASAP -> true
        Pacing.EVEN -> spentKrw + campaign.cpcKrw <= accruedKrw(campaign, now, zone) + slackKrw(campaign)
    }

    /** 지금까지 쌓인 예산. */
    fun accruedKrw(campaign: ServingCampaign, now: Instant, zone: ZoneId): Long {
        val day = now.atZone(zone).toLocalDate()
        val flightStart = maxOf(campaign.startAt, day.atStartOfDay(zone).toInstant())
        val flightEnd = minOf(campaign.endAt, day.plusDays(1).atStartOfDay(zone).toInstant())
        val total = Duration.between(flightStart, flightEnd).toMillis()
        if (total <= 0) return 0
        val elapsed = Duration.between(flightStart, now).toMillis().coerceIn(0, total)
        // 서빙을 조절하는 기준선이라 원 단위 아래 오차는 의미가 없다. 넘침 걱정 없이 실수로 계산한다.
        return (campaign.dailyBudgetKrw.toDouble() * elapsed / total).toLong()
    }

    /** 집행 시작 직후에도 첫 클릭이 나갈 수 있게 두는 여유. 일 예산의 1%와 클릭 1건 값 중 큰 쪽. */
    fun slackKrw(campaign: ServingCampaign): Long = maxOf(campaign.cpcKrw, campaign.dailyBudgetKrw / 100)
}
