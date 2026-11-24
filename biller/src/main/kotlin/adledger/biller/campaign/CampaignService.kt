package adledger.biller.campaign

import adledger.biller.ledger.BudgetKey
import adledger.biller.ledger.BudgetRepository
import adledger.biller.support.BillingCalendar
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional

class CampaignNotFoundException(id: Long) : RuntimeException("campaign $id not found")

class AdvertiserNotFoundException(id: Long) : RuntimeException("advertiser $id not found")

@Service
class CampaignService(
    private val campaigns: CampaignRepository,
    private val budgets: BudgetRepository,
    private val calendar: BillingCalendar,
) {
    fun createAdvertiser(name: String): Advertiser = campaigns.createAdvertiser(name)

    fun create(campaign: NewCampaign): Campaign {
        if (!campaigns.advertiserExists(campaign.advertiserId)) throw AdvertiserNotFoundException(campaign.advertiserId)
        require(campaign.endAt.isAfter(campaign.startAt)) { "endAt은 startAt보다 뒤여야 한다" }
        return campaigns.create(campaign)
    }

    fun list(): List<CampaignDay> = campaigns.withDay(calendar.today())

    /**
     * 일 예산·상태를 바꾼다. 오늘 예산 행이 이미 있으면 그 한도도 같이 바꾸되, 이미 과금한 금액 아래로는 내리지 않는다.
     * 잠금 순서는 campaign → budget_day. 과금 경로는 campaign 행을 잠그지 않으므로 순서가 엇갈리지 않는다.
     */
    @Transactional
    fun update(id: Long, dailyBudgetKrw: Long?, status: CampaignStatus?): Campaign {
        campaigns.lock(id) ?: throw CampaignNotFoundException(id)
        val updated = campaigns.update(id, dailyBudgetKrw, status)
        if (dailyBudgetKrw != null) {
            val today = BudgetKey(id, calendar.today())
            if (budgets.lockExisting(today) != null) budgets.changeLimit(today, dailyBudgetKrw)
        }
        return updated
    }
}
