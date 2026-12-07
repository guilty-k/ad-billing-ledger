package adledger.biller.ledger

import java.time.Instant
import java.time.LocalDate

enum class EntryType { CHARGE, UNBILLED, REVERSAL }

/** 과금 대상 클릭 1건. Kafka 메시지에서 검증을 거쳐 만들어진다. */
data class ClickCharge(
    val eventId: String,
    val campaignId: Long,
    val advertiserId: Long,
    val priceKrw: Long,
    val occurredAt: Instant,
    val partition: Int? = null,
    val offset: Long? = null,
    /** 무효 클릭 판정에만 쓴다. 과금 금액에는 영향을 주지 않는다. */
    val userId: String = "",
    val deviceType: String = "",
)

data class BudgetKey(val campaignId: Long, val budgetDate: LocalDate) : Comparable<BudgetKey> {
    override fun compareTo(other: BudgetKey): Int =
        compareValuesBy(this, other, BudgetKey::campaignId, BudgetKey::budgetDate)
}

data class BudgetDay(val key: BudgetKey, val limitKrw: Long, val spentKrw: Long, val reversedKrw: Long = 0)

data class NewLedgerEntry(
    val idempotencyKey: String,
    val type: EntryType,
    val eventId: String,
    val campaignId: Long,
    val advertiserId: Long,
    val amountKrw: Long,
    val reason: String?,
    val budgetDate: LocalDate,
    val settlementDate: LocalDate,
    val occurredAt: Instant,
    val reversesEntryId: Long? = null,
    val partition: Int? = null,
    val offset: Long? = null,
)

data class LedgerEntry(
    val id: Long,
    val idempotencyKey: String,
    val type: EntryType,
    val eventId: String,
    val campaignId: Long,
    val advertiserId: Long,
    val amountKrw: Long,
    val reason: String?,
    val budgetDate: LocalDate,
    val settlementDate: LocalDate,
    val occurredAt: Instant,
    val recordedAt: Instant,
    val reversesEntryId: Long?,
)

data class RejectedClick(val click: ClickCharge, val reason: String)

data class BatchOutcome(
    val charged: Int = 0,
    val unbilled: Int = 0,
    val duplicates: Int = 0,
    val chargedKrw: Long = 0,
    val rejected: List<RejectedClick> = emptyList(),
)

object IdempotencyKeys {
    fun click(eventId: String) = "click:$eventId"
    fun reversal(eventId: String) = "reversal:$eventId"
}

object Reasons {
    const val OVER_BUDGET = "OVER_BUDGET"
    const val UNKNOWN_CAMPAIGN = "UNKNOWN_CAMPAIGN"
    const val ADVERTISER_MISMATCH = "ADVERTISER_MISMATCH"
}
