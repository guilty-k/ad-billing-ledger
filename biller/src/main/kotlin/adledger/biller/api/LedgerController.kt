package adledger.biller.api

import adledger.biller.ledger.LedgerEntry
import adledger.biller.ledger.LedgerRepository
import adledger.biller.ledger.ReversalResult
import adledger.biller.ledger.ReversalService
import adledger.biller.reconciliation.InvariantChecker
import adledger.biller.reconciliation.InvariantReport
import jakarta.validation.Valid
import jakarta.validation.constraints.NotBlank
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.server.ResponseStatusException

data class ReversalRequest(@field:NotBlank val eventId: String, @field:NotBlank val reason: String)

data class ReversalResponse(val alreadyReversed: Boolean, val entry: LedgerEntry)

@RestController
@RequestMapping("/v1")
class LedgerController(
    private val ledger: LedgerRepository,
    private val reversals: ReversalService,
    private val invariants: InvariantChecker,
) {
    @GetMapping("/ledger")
    fun recent(
        @RequestParam(required = false) campaignId: Long?,
        @RequestParam(defaultValue = "50") limit: Int,
    ): List<LedgerEntry> = ledger.recent(campaignId, limit.coerceIn(1, 500))

    /** 과금 취소. 같은 요청을 여러 번 보내도 취소는 한 번만 일어나고 응답은 같다. */
    @PostMapping("/reversals")
    fun reverse(@Valid @RequestBody request: ReversalRequest): ResponseEntity<ReversalResponse> =
        when (val result = reversals.reverse(request.eventId, request.reason)) {
            is ReversalResult.Reversed -> ResponseEntity.status(HttpStatus.CREATED).body(ReversalResponse(false, result.entry))
            is ReversalResult.AlreadyReversed -> ResponseEntity.ok(ReversalResponse(true, result.entry))
            ReversalResult.NotFound -> throw ResponseStatusException(HttpStatus.NOT_FOUND, "원장에 없는 클릭이다: ${request.eventId}")
            ReversalResult.NothingToReverse ->
                throw ResponseStatusException(HttpStatus.CONFLICT, "과금되지 않은 클릭이라 취소할 금액이 없다: ${request.eventId}")
        }

    /** 원장 불변식 검사. 부하·장애 주입 뒤 정합성을 확인하는 데 쓴다. */
    @GetMapping("/invariants")
    fun invariants(): InvariantReport = invariants.check()
}
