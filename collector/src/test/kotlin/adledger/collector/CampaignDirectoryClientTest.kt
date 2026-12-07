package adledger.collector

import adledger.collector.campaign.CampaignCatalog
import adledger.collector.campaign.CampaignDirectoryClient
import adledger.collector.campaign.Pacing
import adledger.collector.support.CollectorProperties
import adledger.collector.support.Fixtures.NOON
import adledger.collector.support.Fixtures.TODAY
import adledger.collector.support.MutableClock
import adledger.contracts.campaign.v1.Campaign
import adledger.contracts.campaign.v1.CampaignDirectoryGrpc
import adledger.contracts.campaign.v1.ListActiveCampaignsRequest
import adledger.contracts.campaign.v1.ListActiveCampaignsResponse
import adledger.contracts.campaign.v1.PacingMode
import io.grpc.ManagedChannel
import io.grpc.ManagedChannelBuilder
import io.grpc.Server
import io.grpc.ServerBuilder
import io.grpc.Status
import io.grpc.StatusRuntimeException
import io.grpc.stub.StreamObserver
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.catchThrowableOfType
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.time.Duration
import java.util.concurrent.TimeUnit

/** 가짜 biller(gRPC 서버)를 실제 포트에 띄워 스냅숏 갱신과 장애 시 동작을 확인한다. */
class CampaignDirectoryClientTest {
    private val directory = FakeDirectory()
    private val clock = MutableClock(NOON)
    private lateinit var server: Server
    private lateinit var channel: ManagedChannel
    private lateinit var catalog: CampaignCatalog
    private lateinit var client: CampaignDirectoryClient

    @BeforeEach
    fun start() {
        server = ServerBuilder.forPort(0).addService(directory).build().start()
        channel = ManagedChannelBuilder.forAddress("localhost", server.port).usePlaintext().build()
        catalog = CampaignCatalog(clock, properties())
        client = client(callTimeout = Duration.ofSeconds(5))
    }

    private fun properties(callTimeout: Duration = Duration.ofSeconds(5)) = CollectorProperties(
        clickToken = CollectorProperties.ClickToken("test-only-click-token-secret-0123456789"),
        campaigns = CollectorProperties.Campaigns(callTimeout = callTimeout, maxStaleness = Duration.ofSeconds(60)),
    )

    /** 제한 시간은 테스트마다 정한다. 첫 호출은 연결을 맺느라 느릴 수 있어 기본값은 넉넉하게 둔다. */
    private fun client(callTimeout: Duration) = CampaignDirectoryClient(channel, catalog, properties(callTimeout), clock)

    @AfterEach
    fun stop() {
        channel.shutdownNow().awaitTermination(5, TimeUnit.SECONDS)
        server.shutdownNow().awaitTermination(5, TimeUnit.SECONDS)
    }

    @Test
    fun `biller가 내려 준 스냅숏으로 카탈로그를 바꾼다`() {
        directory.campaigns = listOf(
            campaign(id = 1, pacing = PacingMode.PACING_MODE_ASAP).toBuilder().setLedgerReversedKrw(150).build(),
            campaign(id = 2, pacing = PacingMode.PACING_MODE_EVEN),
        )

        client.refresh()

        val snapshot = catalog.fresh()!!
        assertThat(snapshot.budgetDate).isEqualTo(TODAY)
        assertThat(snapshot.receivedAt).isEqualTo(NOON)
        assertThat(snapshot.campaigns.map { it.id }).containsExactly(1, 2)
        assertThat(snapshot.campaigns.map { it.pacing }).containsExactly(Pacing.ASAP, Pacing.EVEN)
        with(snapshot.campaigns.first()) {
            assertThat(cpcKrw).isEqualTo(120)
            assertThat(dailyBudgetKrw).isEqualTo(50_000)
            assertThat(ledgerSpentKrw).isEqualTo(700)
            assertThat(ledgerReversedKrw).isEqualTo(150)
            assertThat(frequencyCapPerDay).isEqualTo(3)
        }
        // 취소액 필드가 없는 응답(이 필드가 생기기 전의 biller)은 0으로 읽힌다.
        assertThat(snapshot.campaigns.last().ledgerReversedKrw).isZero()
    }

    @Test
    fun `모르는 pacing 값이 와도 고르게 쓰는 쪽으로 받아들인다`() {
        // 나중에 biller가 새 방식을 추가해 내려보내는 상황(앞 호환).
        directory.campaigns = listOf(campaign(id = 1).toBuilder().setPacingModeValue(99).build())

        client.refresh()

        assertThat(catalog.fresh()!!.campaigns.single().pacing).isEqualTo(Pacing.EVEN)
    }

    @Test
    fun `biller에 닿지 못하면 마지막 스냅숏을 유지하고 한참 뒤에는 서빙에 내주지 않는다`() {
        directory.campaigns = listOf(campaign(id = 1))
        client.refresh()
        server.shutdownNow().awaitTermination(5, TimeUnit.SECONDS)

        val failure = catchThrowableOfType(StatusRuntimeException::class.java) { client.refresh() }

        assertThat(failure.status.code).isEqualTo(Status.Code.UNAVAILABLE)
        clock.advance(Duration.ofSeconds(59))
        assertThat(catalog.fresh()!!.campaigns).hasSize(1)
        clock.advance(Duration.ofSeconds(2))
        assertThat(catalog.fresh()).isNull()
        assertThat(catalog.isLoaded()).isTrue()
    }

    @Test
    fun `biller가 제한 시간 안에 답하지 않으면 기다리지 않고 실패로 돌아온다`() {
        client.refresh() // 연결을 먼저 맺어 둔다. 재려는 것은 연결 시간이 아니라 응답 대기다.
        directory.delay = Duration.ofSeconds(3)
        val impatient = client(callTimeout = Duration.ofMillis(300))

        val started = System.nanoTime()
        val failure = catchThrowableOfType(StatusRuntimeException::class.java) { impatient.refresh() }
        val elapsed = Duration.ofNanos(System.nanoTime() - started)

        assertThat(failure.status.code).isEqualTo(Status.Code.DEADLINE_EXCEEDED)
        assertThat(elapsed).isLessThan(Duration.ofSeconds(2))
    }

    private fun campaign(id: Long, pacing: PacingMode = PacingMode.PACING_MODE_EVEN): Campaign = Campaign.newBuilder()
        .setCampaignId(id)
        .setAdvertiserId(77)
        .setName("캠페인 $id")
        .setCpcKrw(120)
        .setDailyBudgetKrw(50_000)
        .setFrequencyCapPerDay(3)
        .setLandingUrl("https://example.com/landing")
        .setStartAtMs(NOON.minus(Duration.ofDays(1)).toEpochMilli())
        .setEndAtMs(NOON.plus(Duration.ofDays(1)).toEpochMilli())
        .setPacingMode(pacing)
        .setLedgerSpentKrw(700)
        .build()

    private class FakeDirectory : CampaignDirectoryGrpc.CampaignDirectoryImplBase() {
        @Volatile
        var campaigns: List<Campaign> = emptyList()

        @Volatile
        var delay: Duration = Duration.ZERO

        override fun listActiveCampaigns(
            request: ListActiveCampaignsRequest,
            responseObserver: StreamObserver<ListActiveCampaignsResponse>,
        ) {
            Thread.sleep(delay.toMillis())
            responseObserver.onNext(
                ListActiveCampaignsResponse.newBuilder()
                    .addAllCampaigns(campaigns)
                    .setGeneratedAtMs(NOON.toEpochMilli())
                    .setBudgetDate(TODAY.toString())
                    .build(),
            )
            responseObserver.onCompleted()
        }
    }
}
