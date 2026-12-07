package adledger.biller.ledger

import adledger.biller.campaign.CampaignRepository
import adledger.biller.invalidclick.ClickTraceRepository
import adledger.biller.settlement.SettlementCursor
import adledger.biller.support.BillingCalendar
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional

/**
 * 클릭을 원장에 기록한다.
 *
 * 보장하는 것
 * 1. 같은 event_id는 몇 번이 들어와도 원장에 한 행만 남는다(같은 배치 안의 중복, 재전송, 컨슈머 재시작 뒤 재처리 모두).
 * 2. 캠페인·예산일의 과금 합계는 그날 한도를 넘지 않는다. 넘는 클릭은 0원 UNBILLED 행으로 남는다.
 * 3. budget_day.spent_krw는 항상 같은 트랜잭션에서 원장 합계와 함께 바뀐다.
 * 4. 원장에 새로 들어간 클릭의 판정 재료(click_trace)도 같은 트랜잭션에서 남는다.
 *
 * 방법
 * - 캠페인·예산일 행 잠금(SELECT … FOR UPDATE)으로 같은 예산에 대한 판단을 직렬화한다.
 * - 잠금은 항상 (campaign_id, budget_date) 오름차순으로 잡는다. 배치끼리 캠페인이 겹쳐도 교착이 생기지 않는다.
 * - 원장의 멱등 키 유니크 제약이 최후 방어선이다. 잠금을 우회한 쓰기가 있으면 커밋이 실패하고 배치를 다시 처리한다.
 */
@Service
class BillingService(
    private val ledger: LedgerRepository,
    private val budgets: BudgetRepository,
    private val traces: ClickTraceRepository,
    private val campaigns: CampaignRepository,
    private val cursor: SettlementCursor,
    private val calendar: BillingCalendar,
) {
    @Transactional
    fun recordClicks(clicks: List<ClickCharge>): BatchOutcome {
        if (clicks.isEmpty()) return BatchOutcome()

        val firstOpenDate = cursor.firstOpenDateShared()
        val billing = campaigns.billingInfo(clicks.mapTo(HashSet()) { it.campaignId })

        val rejected = ArrayList<RejectedClick>()
        val accepted = clicks.filter { click ->
            val campaign = billing[click.campaignId]
            when {
                campaign == null -> rejected += RejectedClick(click, Reasons.UNKNOWN_CAMPAIGN)
                campaign.advertiserId != click.advertiserId -> rejected += RejectedClick(click, Reasons.ADVERTISER_MISMATCH)
                else -> return@filter true
            }
            false
        }

        var charged = 0
        var unbilled = 0
        var duplicates = 0
        var chargedKrw = 0L

        val groups = accepted.groupBy { BudgetKey(it.campaignId, calendar.dateOf(it.occurredAt)) }.toSortedMap()
        for ((key, group) in groups) {
            val budget = budgets.lock(key, limitIfAbsent = billing.getValue(key.campaignId).dailyBudgetKrw)
            val seen = ledger.findExistingKeys(group.map { IdempotencyKeys.click(it.eventId) }).toMutableSet()

            var spent = budget.spentKrw
            val entries = ArrayList<NewLedgerEntry>(group.size)
            val recorded = ArrayList<ClickCharge>(group.size)
            for (click in group) {
                val idempotencyKey = IdempotencyKeys.click(click.eventId)
                if (!seen.add(idempotencyKey)) {
                    duplicates++
                    continue
                }
                recorded += click
                val withinBudget = spent + click.priceKrw <= budget.limitKrw
                if (withinBudget) spent += click.priceKrw
                entries += NewLedgerEntry(
                    idempotencyKey = idempotencyKey,
                    type = if (withinBudget) EntryType.CHARGE else EntryType.UNBILLED,
                    eventId = click.eventId,
                    campaignId = click.campaignId,
                    advertiserId = click.advertiserId,
                    amountKrw = if (withinBudget) click.priceKrw else 0,
                    reason = if (withinBudget) null else Reasons.OVER_BUDGET,
                    budgetDate = key.budgetDate,
                    settlementDate = maxOf(key.budgetDate, firstOpenDate),
                    occurredAt = click.occurredAt,
                    partition = click.partition,
                    offset = click.offset,
                )
            }

            val chargedInGroup = entries.count { it.type == EntryType.CHARGE }
            ledger.insertAll(entries)
            traces.insertAll(recorded)
            budgets.apply(
                key,
                spentDelta = spent - budget.spentKrw,
                chargedDelta = chargedInGroup,
                unbilledDelta = entries.size - chargedInGroup,
            )

            charged += chargedInGroup
            unbilled += entries.size - chargedInGroup
            chargedKrw += spent - budget.spentKrw
        }
        return BatchOutcome(charged, unbilled, duplicates, chargedKrw, rejected)
    }
}
