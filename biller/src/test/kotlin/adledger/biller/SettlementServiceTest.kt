package adledger.biller

import adledger.biller.ledger.BillingService
import adledger.biller.ledger.ReversalService
import adledger.biller.settlement.SettlementNotClosableException
import adledger.biller.settlement.SettlementService
import adledger.biller.support.IntegrationTest
import adledger.biller.support.runConcurrently
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.transaction.support.TransactionTemplate
import java.time.Duration
import java.time.LocalDate
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class SettlementServiceTest : IntegrationTest() {
    @Autowired
    lateinit var billing: BillingService

    @Autowired
    lateinit var reversals: ReversalService

    @Autowired
    lateinit var settlements: SettlementService

    @Autowired
    lateinit var transactions: TransactionTemplate

    private val yesterday: LocalDate = TODAY.minusDays(1)
    private val yesterdayNoon = NOON.minus(Duration.ofDays(1))

    @Test
    fun `마감하면 광고주별로 그날의 과금·취소·순액이 확정된다`() {
        val a = campaign(advertiserId = advertiser("A"), cpcKrw = 100)
        val b = campaign(advertiserId = advertiser("B"), cpcKrw = 250, dailyBudgetKrw = 500)
        val reversed = click(a, occurredAt = yesterdayNoon)
        billing.recordClicks(List(4) { click(a, occurredAt = yesterdayNoon) } + reversed)
        billing.recordClicks(List(3) { click(b, occurredAt = yesterdayNoon) }) // 세 번째는 한도 초과
        reversals.reverse(reversed.eventId, "INVALID_CLICK")

        val result = settlements.closeThrough(yesterday)

        assertThat(result.closedThrough).isEqualTo(yesterday)
        val byAdvertiser = result.settlements.associateBy { it.advertiserId }
        with(byAdvertiser.getValue(a.advertiserId)) {
            assertThat(chargeKrw).isEqualTo(500)
            assertThat(reversalKrw).isEqualTo(-100)
            assertThat(netKrw).isEqualTo(400)
            assertThat(chargedClicks).isEqualTo(5)
            assertThat(reversedClicks).isEqualTo(1)
            assertThat(lateEntries).isZero()
        }
        with(byAdvertiser.getValue(b.advertiserId)) {
            assertThat(netKrw).isEqualTo(500)
            assertThat(chargedClicks).isEqualTo(2)
            assertThat(unbilledClicks).isEqualTo(1)
        }
        assertInvariantsHold()
    }

    @Test
    fun `같은 날짜를 다시 마감해도 아무것도 바뀌지 않는다`() {
        val campaign = campaign()
        billing.recordClicks(listOf(click(campaign, occurredAt = yesterdayNoon)))
        settlements.closeThrough(yesterday)

        val again = settlements.closeThrough(yesterday)

        assertThat(again.settlements).isEmpty()
        assertThat(settlements.list(yesterday)).hasSize(1)
    }

    @Test
    fun `오늘과 미래는 마감할 수 없다`() {
        assertThatThrownBy { settlements.closeThrough(TODAY) }.isInstanceOf(SettlementNotClosableException::class.java)
        assertThatThrownBy { settlements.closeThrough(TODAY.plusDays(1)) }.isInstanceOf(SettlementNotClosableException::class.java)
    }

    @Test
    fun `마감 뒤에 도착한 클릭은 마감 금액을 바꾸지 않고 다음 정산의 조정 항목이 된다`() {
        val campaign = campaign(cpcKrw = 100)
        billing.recordClicks(List(3) { click(campaign, occurredAt = yesterdayNoon) })
        settlements.closeThrough(yesterday)

        // 어제 일어난 클릭이 오늘에야 도착했다.
        billing.recordClicks(listOf(click(campaign, occurredAt = yesterdayNoon)))

        // 예산은 발생일(어제)에, 정산은 열려 있는 오늘에 귀속된다.
        assertThat(spent(campaign, yesterday)).isEqualTo(400)
        assertThat(settlements.list(yesterday).single().netKrw).isEqualTo(300)
        assertInvariantsHold()

        clock.advance(Duration.ofDays(1))
        val next = settlements.closeThrough(TODAY).settlements.single()
        assertThat(next.settlementDate).isEqualTo(TODAY)
        assertThat(next.netKrw).isEqualTo(100)
        assertThat(next.lateEntries).isEqualTo(1)
        assertInvariantsHold()
    }

    @Test
    fun `마감 뒤의 취소는 다음 정산에서 음수 조정으로 잡힌다`() {
        val campaign = campaign(cpcKrw = 100)
        val click = click(campaign, occurredAt = yesterdayNoon)
        billing.recordClicks(listOf(click))
        settlements.closeThrough(yesterday)

        reversals.reverse(click.eventId, "INVALID_CLICK")

        assertThat(settlements.list(yesterday).single().netKrw).isEqualTo(100)
        clock.advance(Duration.ofDays(1))
        val next = settlements.closeThrough(TODAY).settlements.single()
        assertThat(next.netKrw).isEqualTo(-100)
        assertThat(next.reversedClicks).isEqualTo(1)
        // 두 정산을 합치면 0원이다.
        assertThat(settlements.list(null).sumOf { it.netKrw }).isZero()
        assertInvariantsHold()
    }

    @Test
    fun `진행 중인 과금이 끝날 때까지 마감이 기다리고 그 과금을 합계에 넣는다`() {
        val campaign = campaign(cpcKrw = 100)
        billing.recordClicks(listOf(click(campaign, occurredAt = yesterdayNoon)))
        val pool = Executors.newFixedThreadPool(3)
        val budgetRowHeld = CountDownLatch(1)
        val releaseBudgetRow = CountDownLatch(1)
        try {
            // ① 테스트가 예산 행을 잡고 있어서, 과금 트랜잭션은 정산 커서를 읽은 뒤 예산 행 앞에서 멈춘다.
            pool.submit {
                transactions.executeWithoutResult {
                    jdbc.sql("SELECT 1 FROM budget_day WHERE campaign_id = :id FOR UPDATE").param("id", campaign.id).query(Int::class.java).list()
                    budgetRowHeld.countDown()
                    releaseBudgetRow.await(20, TimeUnit.SECONDS)
                }
            }
            budgetRowHeld.await(5, TimeUnit.SECONDS)
            val writer = pool.submit(Callable { billing.recordClicks(listOf(click(campaign, occurredAt = yesterdayNoon))) })
            awaitSessionsWaitingOnLock(1)

            // ② 이때 마감을 시작하면, 커밋되지 않은 과금이 있으므로 끝나지 못하고 기다려야 한다.
            val closer = pool.submit(Callable { settlements.closeThrough(yesterday) })
            awaitSessionsWaitingOnLock(2)
            assertThat(closer.isDone).isFalse()

            // ③ 과금이 커밋되면 마감이 이어지고, 그 과금까지 합계에 들어간다.
            releaseBudgetRow.countDown()
            assertThat(writer.get(5, TimeUnit.SECONDS).charged).isEqualTo(1)
            assertThat(closer.get(5, TimeUnit.SECONDS).settlements.single().netKrw).isEqualTo(200)
            assertInvariantsHold()
        } finally {
            releaseBudgetRow.countDown()
            pool.shutdownNow()
        }
    }

    private fun awaitSessionsWaitingOnLock(expected: Int) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (System.nanoTime() < deadline) {
            val waiting = jdbc.sql("SELECT COUNT(*) FROM pg_stat_activity WHERE wait_event_type = 'Lock'").query(Int::class.java).single()
            if (waiting >= expected) return
            Thread.sleep(20)
        }
        throw AssertionError("잠금을 기다리는 세션이 ${'$'}expected개가 되지 않았다")
    }

    @Test
    fun `마감과 과금이 동시에 돌아도 마감 금액과 원장이 어긋나지 않는다`() {
        val campaign = campaign(cpcKrw = 10, dailyBudgetKrw = 1_000_000)
        val writers = List(6) {
            {
                repeat(30) { billing.recordClicks(List(5) { click(campaign, occurredAt = yesterdayNoon) }) }
            }
        }
        val closer = { settlements.closeThrough(yesterday); Unit }

        runConcurrently(writers + closer)

        // 6 × 30 × 5 = 900건이 전부 기록됐고, 마감 전에 커밋된 것은 어제 정산에, 나머지는 오늘 정산에 들어갔다.
        assertThat(ledgerCount(campaign)).isEqualTo(900)
        val closed = settlements.list(yesterday).sumOf { it.netKrw }
        val pending = jdbc.sql("SELECT COALESCE(SUM(amount_krw), 0) FROM ledger_entry WHERE settlement_date = :today")
            .param("today", TODAY)
            .query(Long::class.java)
            .single()
        assertThat(closed + pending).isEqualTo(9_000)
        assertInvariantsHold()
    }
}
