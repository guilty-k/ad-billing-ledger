package adledger.biller

import adledger.biller.ledger.BillingService
import adledger.biller.support.IntegrationTest
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.beans.factory.annotation.Value
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.web.client.RestClient

class CampaignApiTest : IntegrationTest() {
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
    fun `광고주와 캠페인을 만들고 오늘 집계와 함께 조회한다`() {
        val advertiserId = post("/v1/advertisers", mapOf("name" to "테스트 광고주")).body!!["id"]

        val created = post(
            "/v1/campaigns",
            mapOf(
                "advertiserId" to advertiserId,
                "name" to "겨울 세일",
                "cpcKrw" to 120,
                "dailyBudgetKrw" to 50_000,
                "frequencyCapPerDay" to 3,
                "landingUrl" to "https://example.com/sale",
            ),
        )

        assertThat(created.statusCode).isEqualTo(HttpStatus.CREATED)
        assertThat(created.body!!["pacingMode"]).isEqualTo("EVEN")
        assertThat(created.body!!["status"]).isEqualTo("ACTIVE")

        val listed = http.get().uri("/v1/campaigns").retrieve().body(List::class.java)!!
        @Suppress("UNCHECKED_CAST")
        val today = (listed.single() as Map<String, Any>)["today"] as Map<String, Any>
        assertThat(today["limitKrw"]).isEqualTo(50_000)
        assertThat(today["spentKrw"]).isEqualTo(0)
        assertThat(today["remainingKrw"]).isEqualTo(50_000)
    }

    @Test
    fun `잘못된 입력은 400, 없는 광고주·캠페인은 404다`() {
        val advertiserId = advertiser()

        val negativeCpc = post(
            "/v1/campaigns",
            mapOf("advertiserId" to advertiserId, "name" to "x", "cpcKrw" to -1, "dailyBudgetKrw" to 1_000, "landingUrl" to "https://example.com"),
        )
        val unknownAdvertiser = post(
            "/v1/campaigns",
            mapOf("advertiserId" to 9_999_999, "name" to "x", "cpcKrw" to 100, "dailyBudgetKrw" to 1_000, "landingUrl" to "https://example.com"),
        )
        val unknownCampaign = patch("/v1/campaigns/9999999", mapOf("status" to "PAUSED"))

        assertThat(negativeCpc.statusCode).isEqualTo(HttpStatus.BAD_REQUEST)
        assertThat(unknownAdvertiser.statusCode).isEqualTo(HttpStatus.NOT_FOUND)
        assertThat(unknownCampaign.statusCode).isEqualTo(HttpStatus.NOT_FOUND)
        assertThat(negativeCpc.headers.contentType.toString()).startsWith("application/problem+json")
    }

    @Test
    fun `일 예산을 이미 과금한 금액보다 낮추면 오늘 한도는 과금액에서 멈춘다`() {
        val campaign = campaign(cpcKrw = 100, dailyBudgetKrw = 10_000)
        billing.recordClicks(List(30) { click(campaign) }) // 3,000원 과금

        val updated = patch("/v1/campaigns/${campaign.id}", mapOf("dailyBudgetKrw" to 1_000))

        assertThat(updated.statusCode).isEqualTo(HttpStatus.OK)
        assertThat(updated.body!!["dailyBudgetKrw"]).isEqualTo(1_000) // 내일부터 적용될 값
        val todayLimit = jdbc.sql("SELECT limit_krw FROM budget_day WHERE campaign_id = :id").param("id", campaign.id).query(Long::class.java).single()
        assertThat(todayLimit).isEqualTo(3_000)
        // 한도가 찼으므로 다음 클릭은 과금되지 않는다.
        assertThat(billing.recordClicks(listOf(click(campaign))).unbilled).isEqualTo(1)
        assertInvariantsHold()
    }

    @Test
    fun `일 예산을 올리면 오늘 한도도 같이 올라 다시 과금된다`() {
        val campaign = campaign(cpcKrw = 100, dailyBudgetKrw = 300)
        billing.recordClicks(List(4) { click(campaign) }) // 3건 과금, 1건 무과금

        patch("/v1/campaigns/${campaign.id}", mapOf("dailyBudgetKrw" to 1_000))

        assertThat(billing.recordClicks(listOf(click(campaign))).charged).isEqualTo(1)
        assertThat(spent(campaign)).isEqualTo(400)
    }

    private fun post(path: String, body: Map<String, Any?>): ResponseEntity<Map<*, *>> =
        http.post().uri(path).contentType(MediaType.APPLICATION_JSON).body(body).retrieve().toEntity(Map::class.java)

    private fun patch(path: String, body: Map<String, Any?>): ResponseEntity<Map<*, *>> =
        http.patch().uri(path).contentType(MediaType.APPLICATION_JSON).body(body).retrieve().toEntity(Map::class.java)
}
