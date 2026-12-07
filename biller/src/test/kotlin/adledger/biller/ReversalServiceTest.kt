package adledger.biller

import adledger.biller.ledger.BillingService
import adledger.biller.ledger.EntryType
import adledger.biller.ledger.ReversalResult
import adledger.biller.ledger.ReversalService
import adledger.biller.support.IntegrationTest
import adledger.biller.support.runConcurrently
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired

class ReversalServiceTest : IntegrationTest() {
    @Autowired
    lateinit var billing: BillingService

    @Autowired
    lateinit var reversals: ReversalService

    @Test
    fun `취소하면 음수 행이 추가되고 그만큼 예산이 돌아온다`() {
        val campaign = campaign(cpcKrw = 500, dailyBudgetKrw = 1_000)
        val first = click(campaign)
        billing.recordClicks(listOf(first, click(campaign)))
        assertThat(billing.recordClicks(listOf(click(campaign))).unbilled).isEqualTo(1) // 한도 소진

        val result = reversals.reverse(first.eventId, "INVALID_CLICK")

        assertThat(result).isInstanceOf(ReversalResult.Reversed::class.java)
        val entry = (result as ReversalResult.Reversed).entry
        assertThat(entry.type).isEqualTo(EntryType.REVERSAL)
        assertThat(entry.amountKrw).isEqualTo(-500)
        assertThat(entry.reason).isEqualTo("INVALID_CLICK")
        assertThat(spent(campaign)).isEqualTo(500)
        assertThat(reversed(campaign)).isEqualTo(500)
        // 돌아온 예산으로 다음 클릭은 다시 과금된다.
        assertThat(billing.recordClicks(listOf(click(campaign))).charged).isEqualTo(1)
        assertInvariantsHold()
    }

    @Test
    fun `같은 취소 요청이 다시 와도 한 번만 취소한다`() {
        val campaign = campaign(cpcKrw = 300)
        val click = click(campaign)
        billing.recordClicks(listOf(click))
        reversals.reverse(click.eventId, "INVALID_CLICK")

        val again = reversals.reverse(click.eventId, "INVALID_CLICK")

        assertThat(again).isInstanceOf(ReversalResult.AlreadyReversed::class.java)
        assertThat(ledgerCount(campaign, "REVERSAL")).isEqualTo(1)
        assertThat(spent(campaign)).isZero()
    }

    @Test
    fun `동시에 들어온 취소 요청 가운데 하나만 취소를 만든다`() {
        val campaign = campaign(cpcKrw = 300)
        val click = click(campaign)
        billing.recordClicks(listOf(click, click(campaign)))

        val results = runConcurrently(List(8) { { reversals.reverse(click.eventId, "INVALID_CLICK") } })

        assertThat(results.filterIsInstance<ReversalResult.Reversed>()).hasSize(1)
        assertThat(results.filterIsInstance<ReversalResult.AlreadyReversed>()).hasSize(7)
        assertThat(ledgerCount(campaign, "REVERSAL")).isEqualTo(1)
        assertThat(spent(campaign)).isEqualTo(300)
        assertThat(reversed(campaign)).isEqualTo(300)
        assertInvariantsHold()
    }

    @Test
    fun `취소된 클릭이 다시 들어와도 다시 과금하지 않는다`() {
        val campaign = campaign(cpcKrw = 300)
        val click = click(campaign)
        billing.recordClicks(listOf(click))
        reversals.reverse(click.eventId, "INVALID_CLICK")

        val replay = billing.recordClicks(listOf(click))

        assertThat(replay.duplicates).isEqualTo(1)
        assertThat(replay.charged).isZero()
        assertThat(spent(campaign)).isZero()
    }

    @Test
    fun `과금되지 않은 클릭과 원장에 없는 클릭은 취소할 것이 없다`() {
        val campaign = campaign(cpcKrw = 600, dailyBudgetKrw = 1_000)
        val overBudget = click(campaign)
        billing.recordClicks(listOf(click(campaign), overBudget))

        assertThat(reversals.reverse(overBudget.eventId, "INVALID_CLICK")).isEqualTo(ReversalResult.NothingToReverse)
        assertThat(reversals.reverse("clk_never_seen", "INVALID_CLICK")).isEqualTo(ReversalResult.NotFound)
        assertThat(ledgerCount(campaign, "REVERSAL")).isZero()
    }
}
