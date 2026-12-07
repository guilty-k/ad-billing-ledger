package adledger.biller

import adledger.biller.campaign.CampaignStatus
import adledger.biller.ledger.BillingService
import adledger.biller.ledger.ReversalService
import adledger.biller.support.IntegrationTest
import adledger.contracts.campaign.v1.CampaignDirectoryGrpc
import adledger.contracts.campaign.v1.ListActiveCampaignsRequest
import adledger.contracts.campaign.v1.PacingMode
import io.grpc.ManagedChannel
import io.grpc.ManagedChannelBuilder
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import java.time.Duration
import java.util.concurrent.TimeUnit

/** 실제 gRPC 서버에 채널로 붙어 스냅숏 응답을 확인한다. */
class CampaignDirectoryGrpcTest : IntegrationTest() {
    @Autowired
    lateinit var billing: BillingService

    @Autowired
    lateinit var reversals: ReversalService

    private lateinit var channel: ManagedChannel

    @BeforeEach
    fun connect() {
        channel = ManagedChannelBuilder.forAddress("localhost", GRPC_PORT).usePlaintext().build()
    }

    @AfterEach
    fun disconnect() {
        channel.shutdownNow().awaitTermination(5, TimeUnit.SECONDS)
    }

    @Test
    fun `집행 중인 캠페인만 원장 기준 오늘 과금액과 함께 내려 준다`() {
        val serving = campaign(cpcKrw = 100, dailyBudgetKrw = 5_000)
        val paused = campaign()
        campaigns.update(paused.id, null, CampaignStatus.PAUSED)
        val ended = campaign()
        val clicks = List(8) { click(serving) }
        billing.recordClicks(clicks)
        reversals.reverse(clicks.first().eventId, "INVALID_CLICK")
        clock.advance(Duration.ofSeconds(1))
        jdbc.sql("UPDATE campaign SET end_at = :end WHERE id = :id")
            .param("end", clock.instant().minusSeconds(1).atOffset(java.time.ZoneOffset.UTC))
            .param("id", ended.id)
            .update()

        val response = CampaignDirectoryGrpc.newBlockingStub(channel)
            .withDeadlineAfter(5, TimeUnit.SECONDS)
            .listActiveCampaigns(ListActiveCampaignsRequest.getDefaultInstance())

        assertThat(response.budgetDate).isEqualTo(TODAY.toString())
        assertThat(response.generatedAtMs).isEqualTo(clock.millis())
        val only = response.campaignsList.single()
        assertThat(only.campaignId).isEqualTo(serving.id)
        assertThat(only.advertiserId).isEqualTo(serving.advertiserId)
        assertThat(only.cpcKrw).isEqualTo(100)
        assertThat(only.dailyBudgetKrw).isEqualTo(5_000)
        assertThat(only.ledgerSpentKrw).isEqualTo(700)
        assertThat(only.ledgerReversedKrw).isEqualTo(100)
        assertThat(only.pacingMode).isEqualTo(PacingMode.PACING_MODE_ASAP)
        assertThat(only.landingUrl).isEqualTo("https://example.com/landing")
    }
}
