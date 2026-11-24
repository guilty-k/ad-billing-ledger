package adledger.collector

import adledger.collector.click.ClickCollector
import adledger.collector.click.ClickResult
import adledger.collector.serving.AdServer
import adledger.collector.serving.ServeResult
import org.springframework.http.CacheControl
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.RequestHeader
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.util.UriComponentsBuilder
import java.net.URI

data class AdResponse(
    val impressionId: String,
    val campaignId: Long,
    val title: String,
    /** 이 주소를 호출하면 클릭이 기록되고 랜딩 페이지로 이동한다. */
    val clickUrl: String,
)

@RestController
@RequestMapping("/v1")
class ApiControllers(
    private val adServer: AdServer,
    private val clicks: ClickCollector,
) {
    /** 광고 하나를 돌려준다. 보여 줄 광고가 없으면 204. */
    @GetMapping("/ads")
    fun serve(@RequestParam placementId: String, @RequestParam userId: String): ResponseEntity<AdResponse> =
        when (val result = adServer.serve(placementId, userId)) {
            is ServeResult.Filled -> ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .body(
                    AdResponse(
                        impressionId = result.ad.impressionId,
                        campaignId = result.ad.campaignId,
                        title = result.ad.title,
                        clickUrl = UriComponentsBuilder.fromPath("/v1/clicks").queryParam("t", result.ad.clickToken).toUriString(),
                    ),
                )
            is ServeResult.Empty -> ResponseEntity.noContent().header(HEADER_NO_FILL, result.reason.name).build()
        }

    /** 클릭을 기록하고 랜딩 페이지로 보낸다. 같은 주소를 다시 호출해도 과금은 한 번이다. */
    @GetMapping("/clicks")
    fun click(
        @RequestParam("t") token: String,
        @RequestHeader(HttpHeaders.USER_AGENT, required = false) userAgent: String?,
    ): ResponseEntity<Void> =
        when (val result = clicks.collect(token, userAgent)) {
            is ClickResult.Accepted -> redirect(result.landingUrl)
            is ClickResult.Expired -> redirect(result.landingUrl)
            ClickResult.Invalid -> ResponseEntity.badRequest().build()
            ClickResult.Unavailable -> ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                .header(HttpHeaders.RETRY_AFTER, "1")
                .build()
        }

    private fun redirect(url: String): ResponseEntity<Void> =
        ResponseEntity.status(HttpStatus.FOUND).location(URI.create(url)).cacheControl(CacheControl.noStore()).build()

    companion object {
        const val HEADER_NO_FILL = "X-No-Fill"
    }
}
