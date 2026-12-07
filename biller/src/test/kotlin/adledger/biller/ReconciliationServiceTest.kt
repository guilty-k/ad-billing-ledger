package adledger.biller

import adledger.biller.ledger.BillingService
import adledger.biller.ledger.ReversalService
import adledger.biller.reconciliation.DriftKind
import adledger.biller.reconciliation.ReconciliationService
import adledger.biller.settlement.SettlementService
import adledger.biller.support.IntegrationTest
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import java.time.Duration

class ReconciliationServiceTest : IntegrationTest() {
    @Autowired
    lateinit var billing: BillingService

    @Autowired
    lateinit var settlements: SettlementService

    @Autowired
    lateinit var reconciliation: ReconciliationService

    @Autowired
    lateinit var reversals: ReversalService

    @Test
    fun `정상 상태에서는 드리프트가 없다`() {
        val campaign = campaign(cpcKrw = 300, dailyBudgetKrw = 1_000)
        billing.recordClicks(List(5) { click(campaign) })

        val run = reconciliation.run(TODAY, TODAY)

        assertThat(run.checked).isEqualTo(1)
        assertThat(run.driftCount).isZero()
        assertThat(run.finishedAt).isNotNull()
    }

    @Test
    fun `파생 잔액이 원장과 어긋나면 찾아내 원장 기준으로 고친다`() {
        val campaign = campaign(cpcKrw = 100)
        val untouched = campaign(cpcKrw = 100)
        billing.recordClicks(List(5) { click(campaign) } + click(untouched))
        // 누군가 운영 중에 잔액을 직접 고쳤다고 가정한다.
        jdbc.sql("UPDATE budget_day SET spent_krw = spent_krw + 700 WHERE campaign_id = :id").param("id", campaign.id).update()
        assertThat(invariants.check().ok).isFalse()

        val run = reconciliation.run(TODAY, TODAY)

        val drift = run.drifts.single()
        assertThat(drift.kind).isEqualTo(DriftKind.BUDGET_SPENT)
        assertThat(drift.campaignId).isEqualTo(campaign.id)
        assertThat(drift.ledgerKrw).isEqualTo(500)
        assertThat(drift.derivedKrw).isEqualTo(1_200)
        assertThat(drift.corrected).isTrue()
        assertThat(spent(campaign)).isEqualTo(500)
        assertInvariantsHold()
        // 다시 돌리면 깨끗하다.
        assertThat(reconciliation.run(TODAY, TODAY).driftCount).isZero()
    }

    @Test
    fun `파생 취소액이 원장과 어긋나면 찾아내 원장 기준으로 고친다`() {
        val campaign = campaign(cpcKrw = 100)
        val clicks = List(4) { click(campaign) }
        billing.recordClicks(clicks)
        reversals.reverse(clicks.first().eventId, "INVALID_CLICK")
        // 취소액만 틀어졌다. 과금액은 맞다.
        jdbc.sql("UPDATE budget_day SET reversed_krw = 0 WHERE campaign_id = :id").param("id", campaign.id).update()
        assertThat(invariants.check().ok).isFalse()

        val run = reconciliation.run(TODAY, TODAY)

        val drift = run.drifts.single()
        assertThat(drift.kind).isEqualTo(DriftKind.BUDGET_REVERSED)
        assertThat(drift.ledgerKrw).isEqualTo(100)
        assertThat(drift.derivedKrw).isZero()
        assertThat(drift.corrected).isTrue()
        assertThat(reversed(campaign)).isEqualTo(100)
        assertThat(spent(campaign)).isEqualTo(300)
        assertInvariantsHold()
        assertThat(reconciliation.run(TODAY, TODAY).driftCount).isZero()
    }

    @Test
    fun `파생 잔액이 0으로 덮였어도 원장에서 복구한다`() {
        val campaign = campaign(cpcKrw = 100, dailyBudgetKrw = 10_000)
        billing.recordClicks(List(3) { click(campaign) })
        jdbc.sql("UPDATE budget_day SET spent_krw = 0, charged_clicks = 0 WHERE campaign_id = :id").param("id", campaign.id).update()

        val run = reconciliation.run(TODAY, TODAY)

        assertThat(run.drifts.single().corrected).isTrue()
        assertThat(spent(campaign)).isEqualTo(300)
        val charged = jdbc.sql("SELECT charged_clicks FROM budget_day WHERE campaign_id = :id").param("id", campaign.id).query(Long::class.java).single()
        assertThat(charged).isEqualTo(3)
    }

    @Test
    fun `마감된 정산 금액이 원장과 다르면 고치지 않고 기록만 한다`() {
        val campaign = campaign(cpcKrw = 100)
        billing.recordClicks(List(4) { click(campaign, occurredAt = NOON.minus(Duration.ofDays(1))) })
        settlements.closeThrough(TODAY.minusDays(1))
        jdbc.sql("UPDATE settlement SET charge_krw = charge_krw - 100, net_krw = net_krw - 100").update()

        val run = reconciliation.run(TODAY.minusDays(1), TODAY)

        val drift = run.drifts.single()
        assertThat(drift.kind).isEqualTo(DriftKind.SETTLEMENT_TOTAL)
        assertThat(drift.advertiserId).isEqualTo(campaign.advertiserId)
        assertThat(drift.ledgerKrw).isEqualTo(400)
        assertThat(drift.derivedKrw).isEqualTo(300)
        assertThat(drift.corrected).isFalse()
        assertThat(settlements.list(TODAY.minusDays(1)).single().netKrw).isEqualTo(300)
    }
}
