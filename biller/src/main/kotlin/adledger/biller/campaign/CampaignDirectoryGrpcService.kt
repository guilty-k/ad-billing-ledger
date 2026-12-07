package adledger.biller.campaign

import adledger.biller.support.BillingCalendar
import adledger.contracts.campaign.v1.CampaignDirectoryGrpc
import adledger.contracts.campaign.v1.ListActiveCampaignsRequest
import adledger.contracts.campaign.v1.ListActiveCampaignsResponse
import io.grpc.stub.StreamObserver
import org.springframework.stereotype.Service
import adledger.contracts.campaign.v1.Campaign as CampaignMessage
import adledger.contracts.campaign.v1.PacingMode as PacingModeMessage

/** collector가 주기적으로 가져가는 서빙용 캠페인 스냅숏. */
@Service
class CampaignDirectoryGrpcService(
    private val campaigns: CampaignRepository,
    private val calendar: BillingCalendar,
) : CampaignDirectoryGrpc.CampaignDirectoryImplBase() {

    override fun listActiveCampaigns(
        request: ListActiveCampaignsRequest,
        responseObserver: StreamObserver<ListActiveCampaignsResponse>,
    ) {
        val now = calendar.now()
        val today = calendar.dateOf(now)
        val response = ListActiveCampaignsResponse.newBuilder()
            .setGeneratedAtMs(now.toEpochMilli())
            .setBudgetDate(today.toString())
            .addAllCampaigns(campaigns.withDay(today, servingAt = now).map(::toMessage))
            .build()
        responseObserver.onNext(response)
        responseObserver.onCompleted()
    }

    private fun toMessage(day: CampaignDay): CampaignMessage = CampaignMessage.newBuilder()
        .setCampaignId(day.campaign.id)
        .setAdvertiserId(day.campaign.advertiserId)
        .setName(day.campaign.name)
        .setCpcKrw(day.campaign.cpcKrw)
        .setDailyBudgetKrw(day.limitKrw)
        .setFrequencyCapPerDay(day.campaign.frequencyCapPerDay)
        .setLandingUrl(day.campaign.landingUrl)
        .setStartAtMs(day.campaign.startAt.toEpochMilli())
        .setEndAtMs(day.campaign.endAt.toEpochMilli())
        .setPacingMode(
            when (day.campaign.pacingMode) {
                PacingMode.EVEN -> PacingModeMessage.PACING_MODE_EVEN
                PacingMode.ASAP -> PacingModeMessage.PACING_MODE_ASAP
            },
        )
        .setLedgerSpentKrw(day.spentKrw)
        .setLedgerReversedKrw(day.reversedKrw)
        .build()
}
