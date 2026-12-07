package adledger.collector.support

import adledger.collector.campaign.CampaignSnapshot
import adledger.collector.campaign.Pacing
import adledger.collector.campaign.ServingCampaign
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.boot.testcontainers.service.connection.ServiceConnection
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Primary
import org.testcontainers.containers.GenericContainer
import org.testcontainers.kafka.KafkaContainer
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.concurrent.Callable
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/** 테스트가 시각을 정할 수 있는 시계. */
class MutableClock(initial: Instant) : Clock() {
    private val current = AtomicReference(initial)

    fun set(instant: Instant) = current.set(instant)

    fun advance(duration: Duration) {
        current.updateAndGet { it.plus(duration) }
    }

    override fun instant(): Instant = current.get()
    override fun getZone(): ZoneId = ZoneOffset.UTC
    override fun withZone(zone: ZoneId): Clock = this
}

@TestConfiguration(proxyBeanMethods = false)
class TestInfrastructure {
    @Bean
    @ServiceConnection(name = "redis")
    fun redis(): GenericContainer<*> = GenericContainer("redis:8-alpine").withExposedPorts(6379)

    @Bean
    @ServiceConnection
    fun kafka(): KafkaContainer = KafkaContainer("apache/kafka:4.1.0")

    @Bean
    @Primary
    fun testClock(): MutableClock = MutableClock(Fixtures.NOON)
}

object Fixtures {
    val KST: ZoneId = ZoneId.of("Asia/Seoul")
    val TODAY: LocalDate = LocalDate.of(2026, 11, 24)
    val MIDNIGHT: Instant = TODAY.atStartOfDay(KST).toInstant()
    val NOON: Instant = TODAY.atTime(12, 0).atZone(KST).toInstant()

    private val ids = AtomicLong(1_000)

    /** 테스트마다 겹치지 않는 캠페인 ID를 쓴다(Redis 키와 Kafka 키가 섞이지 않게). */
    fun campaign(
        cpcKrw: Long = 100,
        dailyBudgetKrw: Long = 10_000,
        frequencyCapPerDay: Int = 0,
        pacing: Pacing = Pacing.ASAP,
        ledgerSpentKrw: Long = 0,
        ledgerReversedKrw: Long = 0,
        startAt: Instant = NOON.minus(Duration.ofDays(30)),
        endAt: Instant = NOON.plus(Duration.ofDays(30)),
    ) = ServingCampaign(
        id = ids.incrementAndGet(),
        advertiserId = 77,
        name = "캠페인",
        cpcKrw = cpcKrw,
        dailyBudgetKrw = dailyBudgetKrw,
        frequencyCapPerDay = frequencyCapPerDay,
        landingUrl = "https://example.com/landing",
        startAt = startAt,
        endAt = endAt,
        pacing = pacing,
        ledgerSpentKrw = ledgerSpentKrw,
        ledgerReversedKrw = ledgerReversedKrw,
    )

    fun snapshot(vararg campaigns: ServingCampaign, receivedAt: Instant = NOON, budgetDate: LocalDate = TODAY) =
        CampaignSnapshot(campaigns.toList(), budgetDate, generatedAt = receivedAt, receivedAt = receivedAt)
}

/** 작업들을 각자 스레드에서 같은 순간에 시작시키고 결과를 모은다. */
fun <T> runConcurrently(tasks: List<() -> T>): List<T> {
    val start = CyclicBarrier(tasks.size)
    val pool = Executors.newFixedThreadPool(tasks.size)
    try {
        val futures = tasks.map { task ->
            pool.submit(
                Callable {
                    start.await(10, TimeUnit.SECONDS)
                    task()
                },
            )
        }
        return futures.map { it.get(60, TimeUnit.SECONDS) }
    } finally {
        pool.shutdownNow()
    }
}
