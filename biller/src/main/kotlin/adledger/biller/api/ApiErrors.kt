package adledger.biller.api

import adledger.biller.campaign.AdvertiserNotFoundException
import adledger.biller.campaign.CampaignNotFoundException
import adledger.biller.settlement.SettlementNotClosableException
import org.springframework.http.HttpStatus
import org.springframework.http.ProblemDetail
import org.springframework.web.bind.annotation.ExceptionHandler
import org.springframework.web.bind.annotation.RestControllerAdvice
import org.springframework.web.servlet.mvc.method.annotation.ResponseEntityExceptionHandler

/** 오류 응답을 RFC 9457 problem+json으로 통일한다. */
@RestControllerAdvice
class ApiErrors : ResponseEntityExceptionHandler() {

    @ExceptionHandler(CampaignNotFoundException::class, AdvertiserNotFoundException::class)
    fun notFound(e: RuntimeException): ProblemDetail =
        ProblemDetail.forStatusAndDetail(HttpStatus.NOT_FOUND, e.message ?: "not found")

    @ExceptionHandler(IllegalArgumentException::class)
    fun badRequest(e: IllegalArgumentException): ProblemDetail =
        ProblemDetail.forStatusAndDetail(HttpStatus.BAD_REQUEST, e.message ?: "bad request")

    @ExceptionHandler(SettlementNotClosableException::class)
    fun notClosable(e: SettlementNotClosableException): ProblemDetail =
        ProblemDetail.forStatusAndDetail(HttpStatus.CONFLICT, e.message ?: "conflict")
}
