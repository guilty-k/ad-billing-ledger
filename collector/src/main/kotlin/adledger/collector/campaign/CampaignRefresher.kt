package adledger.collector.campaign

import adledger.collector.support.CollectorProperties
import adledger.contracts.campaign.v1.CampaignDirectoryGrpc
import adledger.contracts.campaign.v1.ListActiveCampaignsRequest
import adledger.contracts.campaign.v1.ListActiveCampaignsResponse
import adledger.contracts.campaign.v1.PacingMode
import io.grpc.ManagedChannel
import io.grpc.ManagedChannelBuilder
import io.grpc.StatusRuntimeException
import io.micrometer.core.instrument.MeterRegistry
import org.slf4j.LoggerFactory
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.util.concurrent.TimeUnit

@Configuration
class CampaignClientConfig {
    /** biller로 가는 gRPC 채널. 내부망 통신이라 평문이다. 종료 시 Spring이 shutdown()을 부른다. */
    @Bean(destroyMethod = "shutdown")
    fun campaignDirectoryChannel(properties: CollectorProperties): ManagedChannel =
        ManagedChannelBuilder.forTarget(properties.campaigns.target).usePlaintext().build()
}

/** biller에서 캠페인 스냅숏을 가져와 [CampaignCatalog]를 바꾼다. */
@Component
class CampaignDirectoryClient(
    channel: ManagedChannel,
    private val catalog: CampaignCatalog,
    private val properties: CollectorProperties,
    private val clock: Clock,
) {
    private val stub = CampaignDirectoryGrpc.newBlockingStub(channel)

    /** @throws StatusRuntimeException biller에 닿지 못했거나 제한 시간을 넘겼을 때 */
    fun refresh(): CampaignSnapshot {
        val response = stub
            .withDeadlineAfter(properties.campaigns.callTimeout.toMillis(), TimeUnit.MILLISECONDS)
            .listActiveCampaigns(ListActiveCampaignsRequest.getDefaultInstance())
        return toSnapshot(response).also(catalog::replace)
    }

    private fun toSnapshot(response: ListActiveCampaignsResponse) = CampaignSnapshot(
        campaigns = response.campaignsList.map {
            ServingCampaign(
                id = it.campaignId,
                advertiserId = it.advertiserId,
                name = it.name,
                cpcKrw = it.cpcKrw,
                dailyBudgetKrw = it.dailyBudgetKrw,
                frequencyCapPerDay = it.frequencyCapPerDay,
                landingUrl = it.landingUrl,
                startAt = Instant.ofEpochMilli(it.startAtMs),
                endAt = Instant.ofEpochMilli(it.endAtMs),
                // 모르는 값(나중에 추가된 방식)이 오면 보수적으로 고르게 쓰는 쪽을 택한다.
                pacing = if (it.pacingMode == PacingMode.PACING_MODE_ASAP) Pacing.ASAP else Pacing.EVEN,
                ledgerSpentKrw = it.ledgerSpentKrw,
                ledgerReversedKrw = it.ledgerReversedKrw,
            )
        },
        budgetDate = LocalDate.parse(response.budgetDate),
        generatedAt = Instant.ofEpochMilli(response.generatedAtMs),
        receivedAt = clock.instant(),
    )
}

@Component
@ConditionalOnProperty("adledger.campaigns.refresh-enabled", matchIfMissing = true)
class CampaignRefresher(
    private val client: CampaignDirectoryClient,
    meters: MeterRegistry,
) {
    private val log = LoggerFactory.getLogger(javaClass)
    private val failures = meters.counter("adledger.campaigns.refresh.failures")
    private var consecutiveFailures = 0

    @Scheduled(fixedDelayString = "\${adledger.campaigns.refresh-interval:1s}")
    fun refresh() {
        try {
            client.refresh()
            if (consecutiveFailures > 0) log.info("campaign snapshot refresh recovered after {} failure(s)", consecutiveFailures)
            consecutiveFailures = 0
        } catch (e: StatusRuntimeException) {
            failures.increment()
            // 마지막 스냅숏으로 계속 서빙한다. 로그는 처음과 이후 30번에 한 번만 남긴다.
            if (consecutiveFailures++ % 30 == 0) log.warn("campaign snapshot refresh failed: {}", e.status)
        }
    }
}
