package adledger.biller

import adledger.biller.campaign.Campaign
import adledger.biller.invalidclick.InvalidClickService
import adledger.biller.ledger.BillingService
import adledger.biller.ledger.ClickCharge
import adledger.biller.settlement.SettlementService
import adledger.biller.support.BillerProperties
import adledger.biller.support.IntegrationTest
import adledger.biller.support.runConcurrently
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatIllegalArgumentException
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.beans.factory.annotation.Value
import org.springframework.transaction.support.TransactionTemplate
import org.springframework.web.client.RestClient
import java.time.Duration
import java.time.LocalDate
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class InvalidClickServiceTest : IntegrationTest() {
    @Autowired
    lateinit var billing: BillingService

    @Autowired
    lateinit var invalidClicks: InvalidClickService

    @Autowired
    lateinit var settlements: SettlementService

    @Autowired
    lateinit var transactions: TransactionTemplate

    @Value("\${local.server.port}")
    var port: Int = 0

    @Test
    fun `짧은 간격으로 반복된 클릭은 첫 건만 과금으로 남는다`() {
        val campaign = campaign(cpcKrw = 100)
        val first = clickAt(campaign, "u1", 0)
        val repeats = listOf(clickAt(campaign, "u1", 20), clickAt(campaign, "u1", 50))
        val muchLater = clickAt(campaign, "u1", 200)
        val otherUser = clickAt(campaign, "u2", 10)
        billing.recordClicks(listOf(first, otherUser) + repeats + muchLater)

        val run = invalidClicks.scan()

        assertThat(run.scanned).isEqualTo(5)
        assertThat(run.flagged).isEqualTo(2)
        assertThat(run.reversed).isEqualTo(2)
        assertThat(run.reversedKrw).isEqualTo(200)
        assertThat(reversedEventIds(campaign)).containsExactlyInAnyOrderElementsOf(repeats.map { it.eventId })
        assertThat(reversalReasons(campaign)).containsOnly(InvalidClickService.REASON)
        assertThat(spent(campaign)).isEqualTo(300)
        assertInvariantsHold()
    }

    @Test
    fun `간격이 창과 같으면 무효이고 1초라도 넘으면 유효다`() {
        val campaign = campaign(cpcKrw = 100)
        val onBoundary = clickAt(campaign, "u1", 60)
        val justOutside = clickAt(campaign, "u2", 61)
        billing.recordClicks(listOf(clickAt(campaign, "u1", 0), onBoundary, clickAt(campaign, "u2", 0), justOutside))

        invalidClicks.scan()

        assertThat(reversedEventIds(campaign)).containsExactly(onBoundary.eventId)
    }

    @Test
    fun `사용자를 모르는 클릭과 다른 캠페인의 클릭은 서로 묶어 판정하지 않는다`() {
        val campaign = campaign(cpcKrw = 100)
        val other = campaign(cpcKrw = 100)
        billing.recordClicks(
            listOf(
                clickAt(campaign, "", 0),
                clickAt(campaign, "", 1),
                clickAt(campaign, "u1", 0),
                clickAt(other, "u1", 1),
            ),
        )

        val run = invalidClicks.scan()

        // 사용자를 모르는 클릭은 판정 재료(click_trace)에 들어가지 않는다.
        assertThat(run.scanned).isEqualTo(2)
        assertThat(run.reversed).isZero()
        assertThat(ledgerCount(campaign, "REVERSAL") + ledgerCount(other, "REVERSAL")).isZero()
    }

    @Test
    fun `늦게 도착한 클릭이 사이에 끼면 그 클릭과 뒤의 클릭이 함께 무효가 된다`() {
        val campaign = campaign(cpcKrw = 100)
        val early = clickAt(campaign, "u1", 0)
        val later = clickAt(campaign, "u1", 100)
        billing.recordClicks(listOf(early, later))
        assertThat(invalidClicks.scan().reversed).isZero() // 간격 100초: 둘 다 유효

        val late = clickAt(campaign, "u1", 50) // 발생은 사이, 도착은 나중
        billing.recordClicks(listOf(late))
        val run = invalidClicks.scan()

        assertThat(run.scanned).isEqualTo(1)
        assertThat(run.reversed).isEqualTo(2)
        assertThat(reversedEventIds(campaign)).containsExactlyInAnyOrder(late.eventId, later.eventId)
        assertThat(spent(campaign)).isEqualTo(100)
        assertInvariantsHold()
    }

    @Test
    fun `새 클릭이 없으면 실행을 기록하지 않고, 같은 범위를 다시 훑어도 원장은 그대로다`() {
        val campaign = campaign(cpcKrw = 100)
        billing.recordClicks(listOf(clickAt(campaign, "u1", 0), clickAt(campaign, "u1", 5), clickAt(campaign, "u1", 9)))
        assertThat(invalidClicks.scan().reversed).isEqualTo(2)

        val nothingNew = invalidClicks.scan()
        assertThat(nothingNew.id).isNull()
        assertThat(nothingNew.scanned).isZero()

        // 커서를 옮기기 전에 죽은 실행을 흉내 낸다: 같은 범위를 처음부터 다시 본다.
        jdbc.sql("UPDATE invalid_click_cursor SET last_trace_id = 0").update()
        val replay = invalidClicks.scan()

        assertThat(replay.scanned).isEqualTo(3)
        assertThat(replay.flagged).isZero()
        assertThat(replay.reversed).isZero()
        assertThat(ledgerCount(campaign, "REVERSAL")).isEqualTo(2)
        assertThat(spent(campaign)).isEqualTo(100)
        assertThat(invalidClicks.recent(10).map { it.reversed }).containsExactly(0, 2)
        assertInvariantsHold()
    }

    @Test
    fun `예산 초과로 과금되지 않은 무효 클릭은 취소할 것이 없어 건너뛴다`() {
        val campaign = campaign(cpcKrw = 600, dailyBudgetKrw = 1_000)
        billing.recordClicks(listOf(clickAt(campaign, "u1", 0), clickAt(campaign, "u1", 5)))
        assertThat(ledgerCount(campaign, "UNBILLED")).isEqualTo(1)

        val run = invalidClicks.scan()

        assertThat(run.flagged).isZero()
        assertThat(ledgerCount(campaign, "REVERSAL")).isZero()
        assertThat(spent(campaign)).isEqualTo(600)
    }

    @Test
    fun `정산이 마감된 날의 무효 클릭은 다음 정산일의 조정 항목으로 취소된다`() {
        val campaign = campaign(cpcKrw = 100)
        val yesterday = TODAY.minusDays(1)
        val dayBefore = Duration.ofDays(1).seconds
        billing.recordClicks(listOf(clickAt(campaign, "u1", -dayBefore), clickAt(campaign, "u1", -dayBefore + 5)))
        settlements.closeThrough(yesterday)

        assertThat(invalidClicks.scan().reversed).isEqualTo(1)

        val reversal = jdbc.sql("SELECT budget_date, settlement_date FROM ledger_entry WHERE entry_type = 'REVERSAL'")
            .query { rs, _ -> rs.getObject(1, LocalDate::class.java) to rs.getObject(2, LocalDate::class.java) }
            .single()
        assertThat(reversal).isEqualTo(yesterday to TODAY)
        assertThat(spent(campaign, yesterday)).isEqualTo(100)
        assertInvariantsHold() // 마감된 정산 금액은 바뀌지 않는다
    }

    @Test
    fun `스캔은 진행 중인 과금 트랜잭션이 끝나기를 기다려 그 클릭을 놓치지 않는다`() {
        val slow = campaign(cpcKrw = 100)
        val fast = campaign(cpcKrw = 100)
        val recorded = CountDownLatch(1)
        val mayCommit = CountDownLatch(1)

        // 먼저 시작해 낮은 번호를 받았지만 아직 커밋하지 않은 과금.
        val slowBilling = CompletableFuture.runAsync {
            transactions.executeWithoutResult {
                billing.recordClicks(listOf(clickAt(slow, "u1", 0), clickAt(slow, "u1", 5)))
                recorded.countDown()
                mayCommit.await(30, TimeUnit.SECONDS)
            }
        }
        assertThat(recorded.await(10, TimeUnit.SECONDS)).isTrue()
        // 나중에 시작해 높은 번호를 받고 먼저 커밋한 과금.
        billing.recordClicks(listOf(clickAt(fast, "u2", 0)))

        val scan = CompletableFuture.supplyAsync { invalidClicks.scan() }
        Thread.sleep(700)
        // 기다리지 않고 높은 번호까지 커서를 옮기면 아직 보이지 않는 낮은 번호의 클릭을 영영 건너뛴다.
        assertThat(scan.isDone).isFalse()

        mayCommit.countDown()
        slowBilling.get(10, TimeUnit.SECONDS)
        val run = scan.get(10, TimeUnit.SECONDS)

        assertThat(run.scanned).isEqualTo(3)
        assertThat(run.reversed).isEqualTo(1)
        assertThat(spent(slow)).isEqualTo(100)
        assertInvariantsHold()
    }

    @Test
    fun `과금과 스캔이 동시에 돌아도 무효 클릭을 한 번씩만 취소한다`() {
        val campaign = campaign(cpcKrw = 10, dailyBudgetKrw = 1_000_000)
        val users = 60
        // 사용자마다 유효 1건 + 5초 뒤 무효 1건. 두 클릭은 서로 다른 배치로 나뉘어 들어간다.
        val firsts = List(users) { clickAt(campaign, "u$it", 0) }
        val seconds = List(users) { clickAt(campaign, "u$it", 5) }
        val batches = (firsts.chunked(10) + seconds.chunked(10)).shuffled()

        runConcurrently(
            batches.map { batch -> { billing.recordClicks(batch); Unit } } +
                List(4) { { repeat(5) { invalidClicks.scan() } } },
        )
        invalidClicks.scan()

        assertThat(reversedEventIds(campaign)).containsExactlyInAnyOrderElementsOf(seconds.map { it.eventId })
        assertThat(spent(campaign)).isEqualTo(users * 10L)
        assertThat(jdbc.sql("SELECT COALESCE(SUM(reversed), 0) FROM invalid_click_run").query(Long::class.java).single())
            .isEqualTo(users.toLong())
        assertInvariantsHold()
    }

    @Test
    fun `보존 기간이 지난 판정 재료는 스캔이 끝난 것만 지우고 원장은 그대로 둔다`() {
        val campaign = campaign(cpcKrw = 100)
        val eightDaysAgo = -Duration.ofDays(8).seconds
        billing.recordClicks(
            listOf(clickAt(campaign, "u1", eightDaysAgo), clickAt(campaign, "u1", eightDaysAgo + 5), clickAt(campaign, "u1", 0)),
        )
        assertThat(invalidClicks.scan().reversed).isEqualTo(1)
        // 컨슈머가 밀려 이제야 들어온 오래된 클릭. 아직 스캔되지 않았다.
        billing.recordClicks(listOf(clickAt(campaign, "u2", eightDaysAgo), clickAt(campaign, "u2", eightDaysAgo + 5)))

        val purged = invalidClicks.purgeExpiredTraces()

        assertThat(purged).isEqualTo(2)
        assertThat(traceCount()).isEqualTo(3) // 오늘 클릭 1건 + 스캔 전인 오래된 클릭 2건
        assertThat(ledgerCount(campaign)).isEqualTo(6)
        assertInvariantsHold()
        // 남겨 둔 클릭은 다음 스캔에서 판정받고, 이미 취소된 클릭은 다시 취소되지 않는다.
        assertThat(invalidClicks.scan().reversed).isEqualTo(1)
        assertThat(ledgerCount(campaign, "REVERSAL")).isEqualTo(2)
        assertThat(invalidClicks.purgeExpiredTraces()).isEqualTo(2)
        assertThat(traceCount()).isEqualTo(1)
        assertInvariantsHold()
    }

    @Test
    fun `보존 기간을 판정 창의 두 배보다 짧게 두면 설정을 거부한다`() {
        assertThatIllegalArgumentException().isThrownBy {
            BillerProperties.InvalidClicks(window = Duration.ofSeconds(60), retention = Duration.ofSeconds(119))
        }
        assertThat(BillerProperties.InvalidClicks(window = Duration.ofSeconds(60), retention = Duration.ofSeconds(120)).retention)
            .isEqualTo(Duration.ofMinutes(2))
    }

    @Test
    fun `스캔 API는 실행 결과를 돌려주고 이력에 남긴다`() {
        val campaign = campaign(cpcKrw = 100)
        billing.recordClicks(listOf(clickAt(campaign, "u1", 0), clickAt(campaign, "u1", 3)))
        val http = RestClient.create("http://localhost:$port")

        val run = http.post().uri("/v1/invalid-clicks/scans").retrieve().body(Map::class.java)!!
        val history = http.get().uri("/v1/invalid-clicks/scans?limit=5").retrieve().body(List::class.java)!!

        assertThat(run["rule"]).isEqualTo("RAPID_REPEAT")
        assertThat(run["windowSeconds"]).isEqualTo(60)
        assertThat(run["reversed"]).isEqualTo(1)
        assertThat(run["reversedKrw"]).isEqualTo(100)
        assertThat(history).hasSize(1)
        assertThat((history.single() as Map<*, *>)["id"]).isEqualTo(run["id"])
    }

    private fun clickAt(campaign: Campaign, userId: String, offsetSeconds: Long): ClickCharge =
        click(campaign, occurredAt = NOON.plusSeconds(offsetSeconds), userId = userId)

    private fun traceCount(): Long = jdbc.sql("SELECT COUNT(*) FROM click_trace").query(Long::class.java).single()

    private fun reversedEventIds(campaign: Campaign): List<String> =
        jdbc.sql("SELECT event_id FROM ledger_entry WHERE campaign_id = :id AND entry_type = 'REVERSAL'")
            .param("id", campaign.id)
            .query(String::class.java)
            .list()
            .filterNotNull()

    private fun reversalReasons(campaign: Campaign): List<String> =
        jdbc.sql("SELECT reason FROM ledger_entry WHERE campaign_id = :id AND entry_type = 'REVERSAL'")
            .param("id", campaign.id)
            .query(String::class.java)
            .list()
            .filterNotNull()
}
