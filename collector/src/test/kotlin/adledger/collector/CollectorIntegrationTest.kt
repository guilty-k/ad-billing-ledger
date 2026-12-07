package adledger.collector

import adledger.collector.budget.BudgetCounters
import adledger.collector.budget.Reservation
import adledger.collector.budget.SpendView
import adledger.collector.campaign.CampaignCatalog
import adledger.collector.click.ClickCollector
import adledger.collector.campaign.Pacing
import adledger.collector.campaign.ServingCampaign
import adledger.collector.support.Fixtures
import adledger.collector.support.Fixtures.NOON
import adledger.collector.support.Fixtures.TODAY
import adledger.collector.support.MutableClock
import adledger.collector.support.TestInfrastructure
import adledger.collector.support.runConcurrently
import adledger.contracts.Topics
import adledger.contracts.events.v1.ClickEvent
import org.apache.kafka.clients.consumer.ConsumerConfig
import org.apache.kafka.clients.consumer.KafkaConsumer
import org.apache.kafka.common.serialization.ByteArrayDeserializer
import org.apache.kafka.common.serialization.StringDeserializer
import org.assertj.core.api.Assertions.assertThat
import org.awaitility.Awaitility.await
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.beans.factory.annotation.Qualifier
import org.springframework.beans.factory.annotation.Value
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.kafka.core.KafkaAdmin
import org.springframework.test.context.ActiveProfiles
import org.springframework.web.client.RestClient
import org.testcontainers.containers.GenericContainer
import org.testcontainers.kafka.KafkaContainer
import java.time.Duration
import java.util.UUID
import java.util.concurrent.TimeUnit

/** 실제 Redis·Kafka에 붙어 HTTP 요청부터 Kafka 메시지까지 확인한다. 캠페인 스냅숏은 테스트가 직접 넣는다. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
@Import(TestInfrastructure::class)
class CollectorIntegrationTest {
    @Autowired
    lateinit var catalog: CampaignCatalog

    @Autowired
    lateinit var spendView: SpendView

    @Autowired
    lateinit var counters: BudgetCounters

    @Autowired
    lateinit var clock: MutableClock

    @Autowired
    lateinit var kafkaAdmin: KafkaAdmin

    @Autowired
    lateinit var kafka: KafkaContainer

    @Autowired
    @Qualifier("redis")
    lateinit var redis: GenericContainer<*>

    @Value("\${local.server.port}")
    var port: Int = 0

    private val http: RestClient by lazy {
        RestClient.builder()
            .baseUrl("http://localhost:$port")
            .defaultStatusHandler({ true }) { _, _ -> } // 상태 코드는 테스트가 직접 본다
            .build()
    }

    @BeforeEach
    fun resetClock() {
        clock.set(NOON)
    }

    @Test
    fun `서빙한 광고를 클릭하면 서빙 시점 단가로 클릭 이벤트가 발행되고 랜딩으로 이동한다`() {
        val campaign = serving(Fixtures.campaign(cpcKrw = 350))

        val ad = serve("user-1")
        val click = click(ad.body!!["clickUrl"] as String)

        assertThat(ad.statusCode).isEqualTo(HttpStatus.OK)
        assertThat(ad.body!!["campaignId"]).isEqualTo(campaign.id.toInt())
        assertThat(click.statusCode).isEqualTo(HttpStatus.FOUND)
        assertThat(click.headers.location.toString()).isEqualTo("https://example.com/landing")
        val event = clickEvents(campaign, expected = 1).single()
        assertThat(event.eventId).isEqualTo("clk_${ad.body!!["impressionId"]}")
        assertThat(event.priceKrw).isEqualTo(350)
        assertThat(event.advertiserId).isEqualTo(77)
        assertThat(event.userId).isEqualTo("user-1")
        assertThat(event.occurredAtMs).isEqualTo(NOON.toEpochMilli())
        assertThat(event.deviceType).isEqualTo("desktop") // 테스트 클라이언트의 User-Agent
    }

    @Test
    fun `클릭한 기기 종류를 User-Agent로 나눠 이벤트에 싣는다`() {
        val campaign = serving(Fixtures.campaign())
        val clickUrl = serve("user-1").body!!["clickUrl"] as String

        http.get().uri(clickUrl)
            .header("User-Agent", "Mozilla/5.0 (iPhone; CPU iPhone OS 18_0 like Mac OS X) Mobile/15E148")
            .retrieve().toBodilessEntity()

        assertThat(clickEvents(campaign, expected = 1).single().deviceType).isEqualTo("mobile")
        assertThat(ClickCollector.deviceTypeOf(null)).isEqualTo("unknown")
        assertThat(ClickCollector.deviceTypeOf("Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7)")).isEqualTo("desktop")
        assertThat(ClickCollector.deviceTypeOf("Mozilla/5.0 (Linux; Android 15; Pixel 9)")).isEqualTo("mobile")
    }

    @Test
    fun `같은 클릭 주소를 여러 번 호출해도 같은 event_id가 나가고 소진 카운터는 한 번만 오른다`() {
        val campaign = serving(Fixtures.campaign(cpcKrw = 200))
        val clickUrl = serve("user-1").body!!["clickUrl"] as String

        repeat(3) { assertThat(click(clickUrl).statusCode).isEqualTo(HttpStatus.FOUND) }

        // 발행은 at-least-once다. 세 번 다 나가지만 키가 같아 원장에서 한 번만 과금된다.
        val events = clickEvents(campaign, expected = 3)
        assertThat(events.map { it.eventId }.distinct()).hasSize(1)
        assertThat(counters.spent(listOf(campaign.id), TODAY)[campaign.id]).isEqualTo(200)
    }

    @Test
    fun `위조한 토큰은 400이고 만료된 토큰은 과금 없이 랜딩으로만 보낸다`() {
        val campaign = serving(Fixtures.campaign())
        val clickUrl = serve("user-1").body!!["clickUrl"] as String

        assertThat(click(clickUrl.dropLast(4) + "AAAA").statusCode).isEqualTo(HttpStatus.BAD_REQUEST)
        assertThat(click("/v1/clicks?t=garbage").statusCode).isEqualTo(HttpStatus.BAD_REQUEST)

        clock.advance(Duration.ofMinutes(31))
        val expired = click(clickUrl)
        assertThat(expired.statusCode).isEqualTo(HttpStatus.FOUND)
        assertThat(expired.headers.location.toString()).isEqualTo("https://example.com/landing")
        assertThat(counters.spent(listOf(campaign.id), TODAY)[campaign.id]).isZero()
    }

    @Test
    fun `예산이 차면 서빙을 멈춘다`() {
        val campaign = serving(Fixtures.campaign(cpcKrw = 400, dailyBudgetKrw = 1_000))

        repeat(2) { click(serve("user-$it").body!!["clickUrl"] as String) }
        spendView.refresh() // 800원 소진. 남은 200원으로는 400원짜리 클릭을 받을 수 없다.

        val next = serve("user-9")
        assertThat(next.statusCode).isEqualTo(HttpStatus.NO_CONTENT)
        assertThat(next.headers.getFirst("X-No-Fill")).isEqualTo("NO_ELIGIBLE_CAMPAIGN")
        assertThat(counters.spent(listOf(campaign.id), TODAY)[campaign.id]).isEqualTo(800)
    }

    @Test
    fun `Redis 카운터가 비어 있어도 원장 과금액이 한도에 닿았으면 서빙하지 않는다`() {
        // Redis가 유실됐다고 가정한다: 카운터는 0이지만 스냅숏에 실려 온 원장 과금액은 한도에 가깝다.
        serving(Fixtures.campaign(cpcKrw = 400, dailyBudgetKrw = 1_000, ledgerSpentKrw = 800))

        assertThat(serve("user-1").statusCode).isEqualTo(HttpStatus.NO_CONTENT)
    }

    @Test
    fun `원장에서 취소된 금액만큼은 예산이 찬 캠페인도 다시 서빙한다`() {
        val campaign = serving(Fixtures.campaign(cpcKrw = 400, dailyBudgetKrw = 1_000))
        repeat(2) { click(serve("user-$it").body!!["clickUrl"] as String) }
        spendView.refresh()
        assertThat(serve("user-9").statusCode).isEqualTo(HttpStatus.NO_CONTENT) // 800원 소진

        // biller가 클릭 1건(400원)을 무효로 취소했다: 원장 과금액 400원, 취소액 400원이 스냅숏에 실려 온다.
        serving(campaign.copy(ledgerSpentKrw = 400, ledgerReversedKrw = 400))

        assertThat(serve("user-9").statusCode).isEqualTo(HttpStatus.OK)
        // 카운터 자체는 고치지 않는다. 읽을 때만 뺀다.
        assertThat(counters.spent(listOf(campaign.id), TODAY)[campaign.id]).isEqualTo(800)
    }

    @Test
    fun `취소액이 실려 와도 원장 과금액 아래로는 내려 보지 않는다`() {
        // Redis가 유실돼 카운터는 0인데 취소액은 하루치가 그대로 온다. 빼면 음수가 되지만 원장 과금액이 하한이다.
        serving(Fixtures.campaign(cpcKrw = 400, dailyBudgetKrw = 1_000, ledgerSpentKrw = 800, ledgerReversedKrw = 2_000))

        assertThat(serve("user-1").statusCode).isEqualTo(HttpStatus.NO_CONTENT)
    }

    @Test
    fun `어제 스냅숏의 취소액은 오늘 카운터에서 빼지 않는다`() {
        val campaign = Fixtures.campaign(cpcKrw = 400, dailyBudgetKrw = 1_000, ledgerReversedKrw = 800)
        catalog.replace(Fixtures.snapshot(campaign, receivedAt = clock.instant(), budgetDate = TODAY.minusDays(1)))
        counters.reserveClick(campaign.id, TODAY, "clk_a", 400)
        counters.reserveClick(campaign.id, TODAY, "clk_b", 400)
        spendView.refresh()

        assertThat(serve("user-1").statusCode).isEqualTo(HttpStatus.NO_CONTENT)
    }

    @Test
    fun `단가가 높은 캠페인을 먼저 내보내고 예산이 차면 다음 캠페인으로 넘어간다`() {
        val cheap = Fixtures.campaign(cpcKrw = 100, dailyBudgetKrw = 10_000)
        val expensive = Fixtures.campaign(cpcKrw = 500, dailyBudgetKrw = 500)
        serving(cheap, expensive)

        val first = serve("user-1")
        click(first.body!!["clickUrl"] as String)
        spendView.refresh()
        val second = serve("user-2")

        assertThat(first.body!!["campaignId"]).isEqualTo(expensive.id.toInt())
        assertThat(second.body!!["campaignId"]).isEqualTo(cheap.id.toInt())
    }

    @Test
    fun `같은 유저에게는 하루 상한까지만 보여 주고 다른 유저는 영향받지 않는다`() {
        serving(Fixtures.campaign(frequencyCapPerDay = 3))

        val sameUser = List(5) { serve("user-1").statusCode }

        assertThat(sameUser).containsExactly(HttpStatus.OK, HttpStatus.OK, HttpStatus.OK, HttpStatus.NO_CONTENT, HttpStatus.NO_CONTENT)
        assertThat(serve("user-2").statusCode).isEqualTo(HttpStatus.OK)
    }

    @Test
    fun `동시에 몰려도 Frequency Cap을 넘겨 노출하지 않는다`() {
        val campaign = Fixtures.campaign()

        val allowed = runConcurrently(List(40) { { counters.tryImpression(campaign.id, TODAY, "user-1", capPerDay = 5) } })

        assertThat(allowed.count { it }).isEqualTo(5)
    }

    @Test
    fun `동시에 들어온 같은 클릭은 소진 카운터를 한 번만 올리고 되돌리기도 한 번만 한다`() {
        val campaign = Fixtures.campaign()

        val reservations = runConcurrently(List(20) { { counters.reserveClick(campaign.id, TODAY, "clk_same", 300) } })

        assertThat(reservations.count { it == Reservation.RESERVED }).isEqualTo(1)
        assertThat(counters.spent(listOf(campaign.id), TODAY)[campaign.id]).isEqualTo(300)

        repeat(2) { counters.releaseClick(campaign.id, TODAY, "clk_same", 300) }
        assertThat(counters.spent(listOf(campaign.id), TODAY)[campaign.id]).isZero()
    }

    @Test
    fun `고르게 쓰는 캠페인은 쌓인 예산을 넘어서면 서빙을 쉬고 시간이 지나면 다시 서빙한다`() {
        // 정오부터 한 시간 동안 6,000원을 고르게 쓴다. 분당 100원씩 쌓이고 여유는 100원이다.
        val campaign = Fixtures.campaign(cpcKrw = 100, dailyBudgetKrw = 6_000, pacing = Pacing.EVEN, startAt = NOON, endAt = NOON.plus(Duration.ofHours(1)))

        clock.advance(Duration.ofMinutes(10)) // 1,000원 쌓임
        serving(campaign)
        var served = 0
        while (serve("user-$served").statusCode == HttpStatus.OK && served < 100) {
            counters.reserveClick(campaign.id, TODAY, "clk_pacing_$served", 100)
            spendView.refresh()
            served++
        }
        assertThat(served).isEqualTo(11) // 1,000원 + 여유 100원

        clock.advance(Duration.ofMinutes(1)) // 100원이 더 쌓였다
        serving(campaign)
        assertThat(serve("user-later").statusCode).isEqualTo(HttpStatus.OK)
    }

    @Test
    fun `스냅숏이 너무 낡으면 서빙은 멈추지만 클릭은 계속 받는다`() {
        val campaign = serving(Fixtures.campaign())
        val clickUrl = serve("user-1").body!!["clickUrl"] as String

        clock.advance(Duration.ofSeconds(61)) // biller에 61초째 닿지 못했다
        val stale = serve("user-2")
        val click = click(clickUrl)

        assertThat(stale.statusCode).isEqualTo(HttpStatus.NO_CONTENT)
        assertThat(stale.headers.getFirst("X-No-Fill")).isEqualTo("NOT_READY")
        assertThat(click.statusCode).isEqualTo(HttpStatus.FOUND)
        assertThat(clickEvents(campaign, expected = 1)).hasSize(1)
    }

    @Test
    fun `준비 상태는 스냅숏을 받았는지를 반영한다`() {
        serving(Fixtures.campaign())

        val readiness = http.get().uri("/actuator/health/readiness").retrieve().toEntity(Map::class.java)

        assertThat(readiness.statusCode).isEqualTo(HttpStatus.OK)
        @Suppress("UNCHECKED_CAST")
        val components = readiness.body!!["components"] as Map<String, Any>
        assertThat(components).containsKey("campaignSnapshot")
    }

    @Test
    fun `브로커가 응답하지 않으면 503과 Retry-After를 주고 예약을 되돌리며 복구 뒤 재시도는 성공한다`() {
        val campaign = serving(Fixtures.campaign(cpcKrw = 300))
        val clickUrl = serve("user-1").body!!["clickUrl"] as String

        pause(kafka)
        val failed = try {
            click(clickUrl)
        } finally {
            unpause(kafka)
        }

        assertThat(failed.statusCode).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE)
        assertThat(failed.headers.getFirst("Retry-After")).isEqualTo("1")
        // 성공으로 응답하지 않은 클릭이 소진 카운터에 남아 있으면 안 된다.
        assertThat(counters.spent(listOf(campaign.id), TODAY)[campaign.id]).isZero()

        await().atMost(Duration.ofSeconds(30)).untilAsserted { assertThat(click(clickUrl).statusCode).isEqualTo(HttpStatus.FOUND) }
        assertThat(counters.spent(listOf(campaign.id), TODAY)[campaign.id]).isEqualTo(300)
        assertThat(clickEvents(campaign, expected = 1).map { it.eventId }.distinct()).hasSize(1)
    }

    @Test
    fun `Redis가 응답하지 않아도 클릭은 받고 서빙은 멈춘다`() {
        val campaign = serving(Fixtures.campaign(frequencyCapPerDay = 3))
        val clickUrl = serve("user-1").body!!["clickUrl"] as String

        pause(redis)
        val (click, serve) = try {
            click(clickUrl) to serve("user-2")
        } finally {
            unpause(redis)
        }

        // 과금 정합성은 원장이 지키므로 클릭은 예약 없이 발행한다. 서빙은 상한을 확인할 수 없어 내보내지 않는다.
        assertThat(click.statusCode).isEqualTo(HttpStatus.FOUND)
        assertThat(serve.statusCode).isEqualTo(HttpStatus.NO_CONTENT)
        assertThat(serve.headers.getFirst("X-No-Fill")).isEqualTo("NOT_READY")
        assertThat(clickEvents(campaign, expected = 1)).hasSize(1)
    }

    private fun pause(container: GenericContainer<*>) {
        container.dockerClient.pauseContainerCmd(container.containerId).exec()
    }

    private fun unpause(container: GenericContainer<*>) {
        container.dockerClient.unpauseContainerCmd(container.containerId).exec()
    }

    /** 캠페인을 스냅숏에 올리고 소진액 복사본을 맞춘다. */
    private fun serving(vararg campaigns: ServingCampaign): ServingCampaign {
        catalog.replace(Fixtures.snapshot(*campaigns, receivedAt = clock.instant()))
        spendView.refresh()
        return campaigns.first()
    }

    private fun serve(userId: String): ResponseEntity<Map<*, *>> =
        http.get().uri("/v1/ads?placementId=search-top&userId={user}", userId).retrieve().toEntity(Map::class.java)

    private fun click(url: String): ResponseEntity<Void> = http.get().uri(url).retrieve().toBodilessEntity()

    /** 클릭 토픽을 처음부터 읽어 이 캠페인의 이벤트를 모은다. */
    private fun clickEvents(campaign: ServingCampaign, expected: Int): List<ClickEvent> {
        val properties = kafkaAdmin.configurationProperties + mapOf(
            ConsumerConfig.GROUP_ID_CONFIG to "test-${UUID.randomUUID()}",
            ConsumerConfig.AUTO_OFFSET_RESET_CONFIG to "earliest",
            ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG to StringDeserializer::class.java,
            ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG to ByteArrayDeserializer::class.java,
        )
        val found = ArrayList<ClickEvent>()
        KafkaConsumer<String, ByteArray>(properties).use { consumer ->
            consumer.subscribe(listOf(Topics.CLICK))
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20)
            while (found.size < expected && System.nanoTime() < deadline) {
                consumer.poll(Duration.ofMillis(300)).forEach { record ->
                    if (record.key() == campaign.id.toString()) found += ClickEvent.parseFrom(record.value())
                }
            }
        }
        return found
    }
}
