package adledger.biller

import adledger.biller.ledger.BillingService
import adledger.biller.support.IntegrationTest
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.beans.factory.annotation.Value
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.web.client.RestClient

class LedgerApiTest : IntegrationTest() {
    @Autowired
    lateinit var billing: BillingService

    @Value("\${local.server.port}")
    var port: Int = 0

    private val http: RestClient by lazy {
        RestClient.builder()
            .baseUrl("http://localhost:$port")
            .defaultStatusHandler({ true }) { _, _ -> } // 상태 코드는 테스트가 직접 본다
            .build()
    }

    @Test
    fun `취소 API는 처음에는 201, 반복 요청에는 200과 같은 결과를 준다`() {
        val campaign = campaign(cpcKrw = 250)
        val click = click(campaign)
        billing.recordClicks(listOf(click))

        val first = reverse(click.eventId)
        val second = reverse(click.eventId)

        assertThat(first.statusCode).isEqualTo(HttpStatus.CREATED)
        assertThat(first.body!!["alreadyReversed"]).isEqualTo(false)
        assertThat(second.statusCode).isEqualTo(HttpStatus.OK)
        assertThat(second.body!!["alreadyReversed"]).isEqualTo(true)
        assertThat(entryOf(second.body!!)["id"]).isEqualTo(entryOf(first.body!!)["id"])
        assertThat(entryOf(first.body!!)["amountKrw"]).isEqualTo(-250)
    }

    @Test
    fun `없는 클릭 취소는 404, 과금되지 않은 클릭 취소는 409, 빈 요청은 400이다`() {
        val campaign = campaign(cpcKrw = 600, dailyBudgetKrw = 1_000)
        val overBudget = click(campaign)
        billing.recordClicks(listOf(click(campaign), overBudget))

        assertThat(reverse("clk_never_seen").statusCode).isEqualTo(HttpStatus.NOT_FOUND)
        assertThat(reverse(overBudget.eventId).statusCode).isEqualTo(HttpStatus.CONFLICT)
        assertThat(reverse("").statusCode).isEqualTo(HttpStatus.BAD_REQUEST)
    }

    @Test
    fun `원장 조회와 불변식 검사 결과를 돌려준다`() {
        val campaign = campaign(cpcKrw = 100)
        billing.recordClicks(List(3) { click(campaign) })

        val ledger = http.get().uri("/v1/ledger?campaignId={id}&limit=2", campaign.id).retrieve().body(List::class.java)!!
        val report = http.get().uri("/v1/invariants").retrieve().body(Map::class.java)!!

        assertThat(ledger).hasSize(2)
        assertThat(report["ok"]).isEqualTo(true)
        @Suppress("UNCHECKED_CAST")
        val totals = report["totals"] as Map<String, Any>
        assertThat(totals["chargedClicks"]).isEqualTo(3)
        assertThat(totals["netKrw"]).isEqualTo(300)
    }

    private fun reverse(eventId: String) = http.post().uri("/v1/reversals")
        .contentType(MediaType.APPLICATION_JSON)
        .body(mapOf("eventId" to eventId, "reason" to "INVALID_CLICK"))
        .retrieve()
        .toEntity(Map::class.java)

    @Suppress("UNCHECKED_CAST")
    private fun entryOf(body: Map<*, *>) = body["entry"] as Map<String, Any>
}
