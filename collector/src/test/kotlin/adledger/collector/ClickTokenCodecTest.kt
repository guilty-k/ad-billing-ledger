package adledger.collector

import adledger.collector.click.ClickTokenCodec
import adledger.collector.support.CollectorProperties
import adledger.contracts.collector.v1.ClickToken
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import java.util.Base64

class ClickTokenCodecTest {
    private val codec = codec("test-only-click-token-secret-0123456789")
    private val token = ClickToken.newBuilder()
        .setImpressionId("0f8fad5b-d9cb-469f-a165-70867728950e")
        .setCampaignId(1001)
        .setAdvertiserId(77)
        .setUserId("user-42")
        .setPlacementId("search-top")
        .setPriceKrw(350)
        .setIssuedAtMs(1_795_000_000_000)
        .setExpiresAtMs(1_795_001_800_000)
        .setLandingUrl("https://example.com/landing")
        .build()

    @Test
    fun `서명한 토큰은 그대로 되읽힌다`() {
        val encoded = codec.encode(token)

        assertThat(codec.decode(encoded)).isEqualTo(token)
        assertThat(encoded).matches("[A-Za-z0-9_-]+\\.[A-Za-z0-9_-]+") // URL에 그대로 실을 수 있다
    }

    @Test
    fun `본문을 바꾼 토큰은 거부한다`() {
        val signature = codec.encode(token).substringAfter('.')
        val cheaper = token.toBuilder().setPriceKrw(1).build()
        val forged = Base64.getUrlEncoder().withoutPadding().encodeToString(cheaper.toByteArray()) + "." + signature

        assertThat(codec.decode(forged)).isNull()
    }

    @Test
    fun `다른 키로 서명한 토큰은 거부한다`() {
        val other = codec("another-click-token-secret-9876543210!!")

        assertThat(codec.decode(other.encode(token))).isNull()
    }

    @Test
    fun `형식이 틀린 입력은 예외 없이 거부한다`() {
        for (garbage in listOf("", ".", "abc", "abc.", ".abc", "!!!.???", "a.b.c", codec.encode(token).dropLast(3))) {
            assertThat(codec.decode(garbage)).`as`(garbage).isNull()
        }
    }

    @Test
    fun `짧은 서명 키로는 시작하지 않는다`() {
        assertThatThrownBy { codec("short") }.isInstanceOf(IllegalArgumentException::class.java)
    }

    private fun codec(secret: String) = ClickTokenCodec(CollectorProperties(clickToken = CollectorProperties.ClickToken(secret)))
}
