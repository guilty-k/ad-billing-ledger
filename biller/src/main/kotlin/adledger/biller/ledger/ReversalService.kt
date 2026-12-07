package adledger.biller.ledger

import adledger.biller.settlement.SettlementCursor
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional

sealed interface ReversalResult {
    /** 이번 요청으로 취소했다. */
    data class Reversed(val entry: LedgerEntry) : ReversalResult

    /** 이미 취소돼 있었다. 같은 요청이 다시 와도 결과는 같다. */
    data class AlreadyReversed(val entry: LedgerEntry) : ReversalResult

    /** 그런 클릭이 원장에 없다. */
    data object NotFound : ReversalResult

    /** 과금되지 않은 클릭(예산 초과 등)이라 돌려줄 금액이 없다. */
    data object NothingToReverse : ReversalResult
}

/**
 * 무효 클릭 등으로 과금을 취소한다. 원장 행을 고치지 않고 음수 금액의 REVERSAL 행을 추가한다.
 * 과금 1건은 한 번만 취소된다(멱등 키 + reverses_entry_id 유니크 인덱스).
 */
@Service
class ReversalService(
    private val ledger: LedgerRepository,
    private val budgets: BudgetRepository,
    private val cursor: SettlementCursor,
) {
    @Transactional
    fun reverse(eventId: String, reason: String): ReversalResult {
        val firstOpenDate = cursor.firstOpenDateShared()
        val original = ledger.findByKey(IdempotencyKeys.click(eventId)) ?: return ReversalResult.NotFound
        if (original.type != EntryType.CHARGE) return ReversalResult.NothingToReverse

        // 과금과 같은 잠금을 잡는다. 동시에 들어온 취소 요청은 여기서 한 줄로 선다.
        val key = BudgetKey(original.campaignId, original.budgetDate)
        checkNotNull(budgets.lockExisting(key)) { "budget_day row missing for charged entry ${original.id}" }

        val reversalKey = IdempotencyKeys.reversal(eventId)
        ledger.findByKey(reversalKey)?.let { return ReversalResult.AlreadyReversed(it) }

        ledger.insert(
            NewLedgerEntry(
                idempotencyKey = reversalKey,
                type = EntryType.REVERSAL,
                eventId = eventId,
                campaignId = original.campaignId,
                advertiserId = original.advertiserId,
                amountKrw = -original.amountKrw,
                reason = reason,
                budgetDate = original.budgetDate,
                settlementDate = maxOf(original.budgetDate, firstOpenDate),
                occurredAt = original.occurredAt,
                reversesEntryId = original.id,
            ),
        )
        budgets.apply(key, spentDelta = -original.amountKrw, chargedDelta = 0, unbilledDelta = 0, reversedDelta = original.amountKrw)
        return ReversalResult.Reversed(checkNotNull(ledger.findByKey(reversalKey)))
    }
}
