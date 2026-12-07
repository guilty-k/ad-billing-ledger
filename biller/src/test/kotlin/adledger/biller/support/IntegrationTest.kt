package adledger.biller.support

import adledger.biller.campaign.Campaign
import adledger.biller.campaign.CampaignRepository
import adledger.biller.campaign.NewCampaign
import adledger.biller.campaign.PacingMode
import adledger.biller.ledger.ClickCharge
import adledger.biller.reconciliation.InvariantChecker
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.boot.testcontainers.service.connection.ServiceConnection
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Import
import org.springframework.context.annotation.Primary
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.test.context.ActiveProfiles
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.testcontainers.kafka.KafkaContainer
import org.testcontainers.postgresql.PostgreSQLContainer
import java.net.ServerSocket
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.UUID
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
    @ServiceConnection
    fun postgres(): PostgreSQLContainer = PostgreSQLContainer("postgres:18-alpine")

    @Bean
    @ServiceConnection
    fun kafka(): KafkaContainer = KafkaContainer("apache/kafka:4.1.0")

    @Bean
    @Primary
    fun testClock(): MutableClock = MutableClock(IntegrationTest.NOON)
}

/**
 * 실제 PostgreSQL·Kafka 컨테이너에 붙는 통합 테스트의 바탕.
 * 테스트마다 표를 비우고 시계를 2026-11-24 12:00 KST로 되돌린다.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
@Import(TestInfrastructure::class)
abstract class IntegrationTest {
    @Autowired
    protected lateinit var jdbc: JdbcClient

    @Autowired
    protected lateinit var clock: MutableClock

    @Autowired
    protected lateinit var campaigns: CampaignRepository

    @Autowired
    protected lateinit var invariants: InvariantChecker

    @BeforeEach
    fun resetState() {
        clock.set(NOON)
        // 원장에는 TRUNCATE를 막는 트리거가 있다. 테스트 정리 때만 세션 단위로 트리거를 끈다.
        jdbc.sql(
            """
            DO $$
            BEGIN
                SET LOCAL session_replication_role = replica;
                TRUNCATE reconciliation_drift, reconciliation_run, settlement, ledger_entry, budget_day,
                         impression_day, click_trace, invalid_click_run, campaign, advertiser;
                UPDATE invalid_click_cursor SET last_trace_id = 0;
                UPDATE settlement_cursor SET closed_through = DATE '2000-01-01';
            END $$
            """,
        ).update()
    }

    protected fun advertiser(name: String = "광고주"): Long = campaigns.createAdvertiser(name).id

    protected fun campaign(
        advertiserId: Long = advertiser(),
        cpcKrw: Long = 100,
        dailyBudgetKrw: Long = 10_000,
    ): Campaign = campaigns.create(
        NewCampaign(
            advertiserId = advertiserId,
            name = "캠페인",
            cpcKrw = cpcKrw,
            dailyBudgetKrw = dailyBudgetKrw,
            frequencyCapPerDay = 0,
            pacingMode = PacingMode.ASAP,
            landingUrl = "https://example.com/landing",
            startAt = NOON.minus(Duration.ofDays(30)),
            endAt = NOON.plus(Duration.ofDays(30)),
        ),
    )

    protected fun click(
        campaign: Campaign,
        eventId: String = "clk_${UUID.randomUUID()}",
        priceKrw: Long = campaign.cpcKrw,
        occurredAt: Instant = clock.instant(),
        userId: String = "",
    ) = ClickCharge(eventId, campaign.id, campaign.advertiserId, priceKrw, occurredAt, userId = userId)

    protected fun spent(campaign: Campaign, date: LocalDate = TODAY): Long =
        jdbc.sql("SELECT COALESCE(SUM(spent_krw), 0) FROM budget_day WHERE campaign_id = :id AND budget_date = :date")
            .param("id", campaign.id)
            .param("date", date)
            .query(Long::class.java)
            .single()

    protected fun reversed(campaign: Campaign, date: LocalDate = TODAY): Long =
        jdbc.sql("SELECT COALESCE(SUM(reversed_krw), 0) FROM budget_day WHERE campaign_id = :id AND budget_date = :date")
            .param("id", campaign.id)
            .param("date", date)
            .query(Long::class.java)
            .single()

    protected fun ledgerCount(campaign: Campaign, type: String? = null): Long =
        jdbc.sql("SELECT COUNT(*) FROM ledger_entry WHERE campaign_id = :id AND (CAST(:type AS TEXT) IS NULL OR entry_type = :type)")
            .param("id", campaign.id)
            .param("type", type, java.sql.Types.VARCHAR)
            .query(Long::class.java)
            .single()

    protected fun assertInvariantsHold() {
        val report = invariants.check()
        assertThat(report.invariants.filterNot { it.ok }).isEmpty()
    }

    companion object {
        /** gRPC 서버가 뜰 포트. 테스트가 직접 붙어야 해서 빈 포트를 미리 잡아 둔다. */
        val GRPC_PORT: Int = ServerSocket(0).use { it.localPort }

        @JvmStatic
        @DynamicPropertySource
        fun grpcPort(registry: DynamicPropertyRegistry) {
            registry.add("spring.grpc.server.port") { GRPC_PORT }
        }

        val KST: ZoneId = ZoneId.of("Asia/Seoul")
        val TODAY: LocalDate = LocalDate.of(2026, 11, 24)
        val NOON: Instant = TODAY.atTime(12, 0).atZone(KST).toInstant()
    }
}
