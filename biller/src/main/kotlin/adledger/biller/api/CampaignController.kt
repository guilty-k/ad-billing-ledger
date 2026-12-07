package adledger.biller.api

import adledger.biller.campaign.Advertiser
import adledger.biller.campaign.Campaign
import adledger.biller.campaign.CampaignDay
import adledger.biller.campaign.CampaignService
import adledger.biller.campaign.CampaignStatus
import adledger.biller.campaign.NewCampaign
import adledger.biller.campaign.PacingMode
import adledger.biller.support.BillingCalendar
import jakarta.validation.Valid
import jakarta.validation.constraints.NotBlank
import jakarta.validation.constraints.Positive
import jakarta.validation.constraints.PositiveOrZero
import org.springframework.http.HttpStatus
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PatchMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.ResponseStatus
import org.springframework.web.bind.annotation.RestController
import java.time.Duration
import java.time.Instant
import java.time.LocalDate

data class CreateAdvertiserRequest(@field:NotBlank val name: String)

data class CreateCampaignRequest(
    @field:Positive val advertiserId: Long,
    @field:NotBlank val name: String,
    @field:Positive val cpcKrw: Long,
    @field:PositiveOrZero val dailyBudgetKrw: Long,
    @field:PositiveOrZero val frequencyCapPerDay: Int = 0,
    val pacingMode: PacingMode = PacingMode.EVEN,
    @field:NotBlank val landingUrl: String,
    /** 비우면 지금부터. */
    val startAt: Instant? = null,
    /** 비우면 시작 30일 뒤까지. */
    val endAt: Instant? = null,
)

data class UpdateCampaignRequest(
    @field:PositiveOrZero val dailyBudgetKrw: Long? = null,
    val status: CampaignStatus? = null,
)

data class CampaignView(
    val id: Long,
    val advertiserId: Long,
    val name: String,
    val cpcKrw: Long,
    val dailyBudgetKrw: Long,
    val frequencyCapPerDay: Int,
    val pacingMode: PacingMode,
    val landingUrl: String,
    val status: CampaignStatus,
    val startAt: Instant,
    val endAt: Instant,
    val today: Today? = null,
) {
    data class Today(
        val budgetDate: LocalDate,
        val limitKrw: Long,
        val spentKrw: Long,
        val remainingKrw: Long,
        val chargedClicks: Long,
        val unbilledClicks: Long,
        val impressions: Long,
        val reversedKrw: Long,
    )

    companion object {
        fun of(campaign: Campaign, day: CampaignDay? = null) = CampaignView(
            id = campaign.id,
            advertiserId = campaign.advertiserId,
            name = campaign.name,
            cpcKrw = campaign.cpcKrw,
            dailyBudgetKrw = campaign.dailyBudgetKrw,
            frequencyCapPerDay = campaign.frequencyCapPerDay,
            pacingMode = campaign.pacingMode,
            landingUrl = campaign.landingUrl,
            status = campaign.status,
            startAt = campaign.startAt,
            endAt = campaign.endAt,
            today = day?.let {
                Today(it.budgetDate, it.limitKrw, it.spentKrw, it.limitKrw - it.spentKrw, it.chargedClicks, it.unbilledClicks, it.impressions, it.reversedKrw)
            },
        )
    }
}

@RestController
@RequestMapping("/v1")
class CampaignController(
    private val campaigns: CampaignService,
    private val calendar: BillingCalendar,
) {
    @PostMapping("/advertisers")
    @ResponseStatus(HttpStatus.CREATED)
    fun createAdvertiser(@Valid @RequestBody request: CreateAdvertiserRequest): Advertiser =
        campaigns.createAdvertiser(request.name)

    @PostMapping("/campaigns")
    @ResponseStatus(HttpStatus.CREATED)
    fun create(@Valid @RequestBody request: CreateCampaignRequest): CampaignView {
        val startAt = request.startAt ?: calendar.now()
        val created = campaigns.create(
            NewCampaign(
                advertiserId = request.advertiserId,
                name = request.name,
                cpcKrw = request.cpcKrw,
                dailyBudgetKrw = request.dailyBudgetKrw,
                frequencyCapPerDay = request.frequencyCapPerDay,
                pacingMode = request.pacingMode,
                landingUrl = request.landingUrl,
                startAt = startAt,
                endAt = request.endAt ?: startAt.plus(Duration.ofDays(30)),
            ),
        )
        return CampaignView.of(created)
    }

    @GetMapping("/campaigns")
    fun list(): List<CampaignView> = campaigns.list().map { CampaignView.of(it.campaign, it) }

    @PatchMapping("/campaigns/{id}")
    fun update(@PathVariable id: Long, @Valid @RequestBody request: UpdateCampaignRequest): CampaignView =
        CampaignView.of(campaigns.update(id, request.dailyBudgetKrw, request.status))
}
