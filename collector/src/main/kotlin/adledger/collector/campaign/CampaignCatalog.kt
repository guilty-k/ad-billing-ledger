package adledger.collector.campaign

import adledger.collector.support.CollectorProperties
import org.springframework.stereotype.Component
import java.time.Clock
import java.time.Instant
import java.time.LocalDate

enum class Pacing { EVEN, ASAP }

/** 서빙에 필요한 캠페인 정보. biller가 내려 준 스냅숏의 한 줄이다. */
data class ServingCampaign(
    val id: Long,
    val advertiserId: Long,
    val name: String,
    val cpcKrw: Long,
    val dailyBudgetKrw: Long,
    val frequencyCapPerDay: Int,
    val landingUrl: String,
    val startAt: Instant,
    val endAt: Instant,
    val pacing: Pacing,
    /** 원장 기준 과금액. [CampaignSnapshot.budgetDate]의 값이다. */
    val ledgerSpentKrw: Long,
    /** 원장 기준 취소액(양수). 같은 예산일의 값이고 [ledgerSpentKrw]에는 이미 빠져 있다. */
    val ledgerReversedKrw: Long = 0,
) {
    fun isRunningAt(now: Instant): Boolean = !now.isBefore(startAt) && now.isBefore(endAt)
}

data class CampaignSnapshot(
    val campaigns: List<ServingCampaign>,
    val budgetDate: LocalDate,
    /** biller가 스냅숏을 만든 시각. */
    val generatedAt: Instant,
    /** collector가 받은 시각. 낡았는지는 이 값으로 판단한다(두 서버의 시계 차이에 영향받지 않는다). */
    val receivedAt: Instant,
)

/**
 * 메모리에 든 캠페인 스냅숏. 서빙 경로는 이 객체만 읽는다.
 * biller에 연결하지 못하면 마지막 스냅숏을 계속 쓰다가, 너무 낡으면 서빙에 내주지 않는다.
 */
@Component
class CampaignCatalog(private val clock: Clock, private val properties: CollectorProperties) {
    @Volatile
    private var snapshot: CampaignSnapshot? = null

    fun replace(snapshot: CampaignSnapshot) {
        this.snapshot = snapshot
    }

    /** 한 번이라도 스냅숏을 받았는가. 준비 상태(readiness) 판단에 쓴다. */
    fun isLoaded(): Boolean = snapshot != null

    fun latest(): CampaignSnapshot? = snapshot

    /** 서빙에 써도 되는 스냅숏. 없거나 낡았으면 null. */
    fun fresh(): CampaignSnapshot? =
        snapshot?.takeIf { clock.instant().isBefore(it.receivedAt.plus(properties.campaigns.maxStaleness)) }
}
