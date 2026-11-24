package adledger.biller

import adledger.biller.ledger.BillingService
import adledger.biller.ledger.ClickCharge
import adledger.biller.ledger.Reasons
import adledger.biller.support.IntegrationTest
import adledger.biller.support.runConcurrently
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.dao.DataAccessException
import java.time.Instant

class BillingServiceTest : IntegrationTest() {
    @Autowired
    lateinit var billing: BillingService

    @Test
    fun `같은 클릭이 한 배치에 여러 번 들어와도 한 번만 과금한다`() {
        val campaign = campaign(cpcKrw = 100)
        val click = click(campaign)

        val outcome = billing.recordClicks(listOf(click, click, click))

        assertThat(outcome.charged).isEqualTo(1)
        assertThat(outcome.duplicates).isEqualTo(2)
        assertThat(ledgerCount(campaign)).isEqualTo(1)
        assertThat(spent(campaign)).isEqualTo(100)
    }

    @Test
    fun `이미 기록한 클릭이 다시 와도 원장과 잔액이 변하지 않는다`() {
        val campaign = campaign(cpcKrw = 100)
        val clicks = List(5) { click(campaign) }
        billing.recordClicks(clicks)

        val replay = billing.recordClicks(clicks + click(campaign))

        assertThat(replay.duplicates).isEqualTo(5)
        assertThat(replay.charged).isEqualTo(1)
        assertThat(ledgerCount(campaign)).isEqualTo(6)
        assertThat(spent(campaign)).isEqualTo(600)
        assertInvariantsHold()
    }

    @Test
    fun `예산을 넘는 클릭은 0원으로 기록하고 과금 합계는 한도를 넘지 않는다`() {
        val campaign = campaign(cpcKrw = 300, dailyBudgetKrw = 1_000)

        val outcome = billing.recordClicks(List(5) { click(campaign) })

        // 300원 × 3 = 900원까지 과금. 네 번째부터는 한도 1,000원을 넘는다.
        assertThat(outcome.charged).isEqualTo(3)
        assertThat(outcome.unbilled).isEqualTo(2)
        assertThat(outcome.chargedKrw).isEqualTo(900)
        assertThat(spent(campaign)).isEqualTo(900)
        assertThat(ledgerCount(campaign, "UNBILLED")).isEqualTo(2)
        val reasons = jdbc.sql("SELECT DISTINCT reason FROM ledger_entry WHERE entry_type = 'UNBILLED'").query(String::class.java).list()
        assertThat(reasons).containsExactly(Reasons.OVER_BUDGET)
        assertInvariantsHold()
    }

    @Test
    fun `단가가 섞여 있으면 한도 안에 들어가는 클릭만 골라 과금한다`() {
        val campaign = campaign(cpcKrw = 100, dailyBudgetKrw = 1_000)

        val outcome = billing.recordClicks(
            listOf(click(campaign, priceKrw = 700), click(campaign, priceKrw = 400), click(campaign, priceKrw = 300)),
        )

        // 700 과금 → 400은 넘어서 0원 → 300은 딱 맞아 과금
        assertThat(outcome.charged).isEqualTo(2)
        assertThat(outcome.unbilled).isEqualTo(1)
        assertThat(spent(campaign)).isEqualTo(1_000)
    }

    @Test
    fun `여러 스레드가 중복이 섞인 클릭을 동시에 기록해도 한 번씩만 과금하고 한도를 지킨다`() {
        val campaign = campaign(cpcKrw = 100, dailyBudgetKrw = 25_000)
        val distinct = List(400) { click(campaign) }
        val threads = 8
        // 스레드마다 전체 클릭을 다른 순서로, 50건씩 끊어서 넣는다. 모든 클릭이 8번씩 들어온다.
        val workloads = List(threads) { distinct.shuffled().chunked(50) }

        val outcomes = runConcurrently(workloads.map { batches -> { batches.map(billing::recordClicks) } }).flatten()

        // 400건 × 100원 = 40,000원어치가 들어왔지만 한도는 25,000원이다.
        assertThat(outcomes.sumOf { it.charged }).isEqualTo(250)
        assertThat(outcomes.sumOf { it.unbilled }).isEqualTo(150)
        assertThat(outcomes.sumOf { it.duplicates }).isEqualTo(400 * (threads - 1))
        assertThat(ledgerCount(campaign)).isEqualTo(400)
        assertThat(spent(campaign)).isEqualTo(25_000)
        assertInvariantsHold()
    }

    @Test
    fun `캠페인 순서가 엇갈린 배치를 동시에 처리해도 교착 없이 끝난다`() {
        val a = campaign()
        val b = campaign()
        val rounds = 40
        val forward = List(rounds) { listOf(click(a), click(b)) }
        val backward = List(rounds) { listOf(click(b), click(a)) }

        runConcurrently(
            listOf(
                { forward.forEach(billing::recordClicks) },
                { backward.forEach(billing::recordClicks) },
                { forward.forEach(billing::recordClicks) },
                { backward.forEach(billing::recordClicks) },
            ),
        )

        assertThat(ledgerCount(a)).isEqualTo(rounds * 2L)
        assertThat(ledgerCount(b)).isEqualTo(rounds * 2L)
        assertInvariantsHold()
    }

    @Test
    fun `모르는 캠페인이나 광고주가 맞지 않는 클릭은 원장에 넣지 않고 거부한다`() {
        val campaign = campaign()
        val unknown = ClickCharge("clk_unknown", 9_999_999, campaign.advertiserId, 100, clock.instant())
        val wrongAdvertiser = click(campaign).copy(advertiserId = campaign.advertiserId + 1)

        val outcome = billing.recordClicks(listOf(unknown, wrongAdvertiser, click(campaign)))

        assertThat(outcome.charged).isEqualTo(1)
        assertThat(outcome.rejected.map { it.reason })
            .containsExactly(Reasons.UNKNOWN_CAMPAIGN, Reasons.ADVERTISER_MISMATCH)
        assertThat(ledgerCount(campaign)).isEqualTo(1)
    }

    @Test
    fun `예산일은 한국 시간 자정에 바뀐다`() {
        val campaign = campaign(cpcKrw = 400, dailyBudgetKrw = 500)
        val beforeMidnight = Instant.parse("2026-11-24T14:59:59Z") // 11/24 23:59:59 KST
        val afterMidnight = Instant.parse("2026-11-24T15:00:00Z") // 11/25 00:00:00 KST

        val outcome = billing.recordClicks(
            listOf(click(campaign, occurredAt = beforeMidnight), click(campaign, occurredAt = afterMidnight)),
        )

        // 하루 한도는 500원이지만 서로 다른 예산일이라 둘 다 과금된다.
        assertThat(outcome.charged).isEqualTo(2)
        assertThat(spent(campaign, TODAY)).isEqualTo(400)
        assertThat(spent(campaign, TODAY.plusDays(1))).isEqualTo(400)
    }

    @Test
    fun `원장 행은 고치거나 지울 수 없다`() {
        val campaign = campaign()
        billing.recordClicks(listOf(click(campaign)))

        assertThatThrownBy { jdbc.sql("UPDATE ledger_entry SET amount_krw = 1").update() }
            .isInstanceOf(DataAccessException::class.java)
            .hasMessageContaining("append-only")
        assertThatThrownBy { jdbc.sql("DELETE FROM ledger_entry").update() }
            .isInstanceOf(DataAccessException::class.java)
            .hasMessageContaining("append-only")
        assertThat(ledgerCount(campaign)).isEqualTo(1)
    }

    @Test
    fun `한도를 넘는 잔액은 DB 제약이 거부한다`() {
        val campaign = campaign(cpcKrw = 100, dailyBudgetKrw = 1_000)
        billing.recordClicks(listOf(click(campaign)))

        assertThatThrownBy { jdbc.sql("UPDATE budget_day SET spent_krw = limit_krw + 1").update() }
            .isInstanceOf(DataAccessException::class.java)
            .hasMessageContaining("budget_day_within_limit")
    }
}
