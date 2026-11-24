package adledger.biller.api

import adledger.biller.reconciliation.ReconciliationRun
import adledger.biller.reconciliation.ReconciliationService
import adledger.biller.settlement.CloseResult
import adledger.biller.settlement.Settlement
import adledger.biller.settlement.SettlementNotClosableException
import adledger.biller.settlement.SettlementService
import adledger.biller.support.BillingCalendar
import org.springframework.http.HttpStatus
import org.springframework.http.ProblemDetail
import org.springframework.web.bind.annotation.ExceptionHandler
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import java.time.LocalDate

data class CloseSettlementRequest(val through: LocalDate? = null)

data class SettlementsResponse(val closedThrough: LocalDate, val settlements: List<Settlement>)

data class ReconciliationRequest(val from: LocalDate? = null, val to: LocalDate? = null)

@RestController
@RequestMapping("/v1")
class SettlementController(
    private val settlements: SettlementService,
    private val reconciliation: ReconciliationService,
    private val calendar: BillingCalendar,
) {
    /** 정산 마감. 날짜를 비우면 어제까지 마감한다. 이미 마감된 날짜면 아무것도 바꾸지 않는다. */
    @PostMapping("/settlements/close")
    fun close(@RequestBody(required = false) request: CloseSettlementRequest?): CloseResult =
        settlements.closeThrough(request?.through ?: calendar.today().minusDays(1))

    @GetMapping("/settlements")
    fun settlements(@RequestParam(required = false) date: LocalDate?): SettlementsResponse =
        SettlementsResponse(settlements.closedThrough(), settlements.list(date))

    /** 재집계 실행. 범위를 비우면 오늘 하루를 본다. */
    @PostMapping("/reconciliations")
    fun reconcile(@RequestBody(required = false) request: ReconciliationRequest?): ReconciliationRun {
        val to = request?.to ?: calendar.today()
        return reconciliation.run(request?.from ?: to, to)
    }

    @GetMapping("/reconciliations")
    fun reconciliations(@RequestParam(defaultValue = "10") limit: Int): List<ReconciliationRun> =
        reconciliation.recent(limit.coerceIn(1, 100))

    @ExceptionHandler(SettlementNotClosableException::class)
    fun notClosable(e: SettlementNotClosableException): ProblemDetail =
        ProblemDetail.forStatusAndDetail(HttpStatus.CONFLICT, e.message ?: "conflict")
}
