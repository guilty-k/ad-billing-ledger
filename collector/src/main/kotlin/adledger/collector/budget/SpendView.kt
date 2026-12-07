package adledger.collector.budget

import adledger.collector.campaign.CampaignCatalog
import adledger.collector.campaign.CampaignSnapshot
import adledger.collector.campaign.ServingCampaign
import adledger.collector.support.CollectorProperties
import adledger.collector.support.toDate
import io.micrometer.core.instrument.MeterRegistry
import org.slf4j.LoggerFactory
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.dao.DataAccessException
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component
import java.time.Clock
import java.time.Instant
import java.time.LocalDate

/**
 * 서빙이 보는 "캠페인이 오늘 얼마나 썼나".
 *
 * 요청마다 Redis를 읽지 않도록 소진 카운터를 주기적으로 로컬에 복사해 둔다.
 * 소진액은 (Redis 카운터 − 원장 취소액)과 원장 과금액 가운데 큰 쪽이다. 뒤의 두 값은 스냅숏에 실려 온다.
 * - Redis 카운터는 방금 받은 클릭까지 반영하지만 유실될 수 있고, 나중에 취소된 클릭도 그대로 들어 있다.
 *   그래서 원장이 알려 준 취소액을 빼고 본다. 카운터 자체는 고치지 않으므로 몇 번을 읽어도 결과가 같다.
 * - 원장 과금액은 정확하지만 Kafka 처리 지연만큼 늦다.
 * 큰 쪽을 쓰면 Redis가 비워져도 과다 서빙이 이어지지 않는다.
 */
@Component
class SpendView(
    private val counters: BudgetCounters,
    private val catalog: CampaignCatalog,
    private val properties: CollectorProperties,
    private val clock: Clock,
) {
    private data class Copy(val date: LocalDate, val spent: Map<Long, Long>, val copiedAt: Instant)

    @Volatile
    private var copy: Copy? = null

    /** Redis 카운터를 로컬로 복사한다. @throws DataAccessException Redis에 닿지 못했을 때 */
    fun refresh() {
        val snapshot = catalog.latest() ?: return
        val now = clock.instant()
        val today = now.toDate(properties.zone)
        copy = Copy(today, counters.spent(snapshot.campaigns.map { it.id }, today), now)
    }

    /**
     * 캠페인의 오늘 소진액. 로컬 복사본이 없거나 낡았으면 null이고, 그때는 서빙하지 않는다.
     * (모르는 채로 서빙하면 예산을 넘겨 노출하게 되고, 그 클릭은 과금되지 않아 플랫폼 손실이 된다.)
     */
    fun spentToday(campaign: ServingCampaign, snapshot: CampaignSnapshot, now: Instant): Long? {
        val today = now.toDate(properties.zone)
        val current = copy?.takeIf { it.date == today && now.isBefore(it.copiedAt.plus(properties.budget.maxStaleness)) }
            ?: return null
        val sameDay = snapshot.budgetDate == today
        val reversed = if (sameDay) campaign.ledgerReversedKrw else 0L
        val fast = ((current.spent[campaign.id] ?: 0L) - reversed).coerceAtLeast(0)
        val ledger = if (sameDay) campaign.ledgerSpentKrw else 0L
        return maxOf(fast, ledger)
    }
}

@Component
@ConditionalOnProperty("adledger.budget.refresh-enabled", matchIfMissing = true)
class SpendRefresher(private val view: SpendView, meters: MeterRegistry) {
    private val log = LoggerFactory.getLogger(javaClass)
    private val failures = meters.counter("adledger.budget.refresh.failures")
    private var consecutiveFailures = 0

    @Scheduled(fixedDelayString = "\${adledger.budget.refresh-interval:200ms}")
    fun refresh() {
        try {
            view.refresh()
            consecutiveFailures = 0
        } catch (e: DataAccessException) {
            failures.increment()
            if (consecutiveFailures++ % 100 == 0) log.warn("spend counter refresh failed: {}", e.message)
        }
    }
}
