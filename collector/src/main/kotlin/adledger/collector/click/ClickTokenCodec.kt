package adledger.collector.click

import adledger.collector.support.CollectorProperties
import adledger.contracts.collector.v1.ClickToken
import com.google.protobuf.InvalidProtocolBufferException
import org.springframework.stereotype.Component
import java.security.MessageDigest
import java.util.Base64
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * 클릭 URL에 싣는 토큰. `base64url(본문).base64url(HMAC-SHA256(본문))` 형식이다.
 *
 * 서빙 시점의 단가·캠페인·랜딩 주소를 본문에 넣고 서명한다.
 * - 클라이언트가 단가나 캠페인을 바꿀 수 없다.
 * - 리다이렉트 주소가 서명된 값이라 오픈 리다이렉트로 악용되지 않는다.
 * - 클릭을 받을 때 캠페인을 조회할 필요가 없다.
 */
@Component
class ClickTokenCodec(properties: CollectorProperties) {
    private val key = SecretKeySpec(properties.clickToken.secret.toByteArray(), ALGORITHM)

    fun encode(token: ClickToken): String {
        val body = token.toByteArray()
        return ENCODER.encodeToString(body) + "." + ENCODER.encodeToString(sign(body))
    }

    /** 서명이 맞으면 본문을 돌려준다. 형식이 틀렸거나 서명이 다르면 null. 만료 여부는 호출 쪽이 본다. */
    fun decode(encoded: String): ClickToken? {
        val separator = encoded.indexOf('.')
        if (separator <= 0 || separator == encoded.length - 1) return null
        return try {
            val body = DECODER.decode(encoded.substring(0, separator))
            val signature = DECODER.decode(encoded.substring(separator + 1))
            // 서명 비교는 걸린 시간으로 내용을 추측할 수 없게 상수 시간으로 한다.
            if (!MessageDigest.isEqual(sign(body), signature)) return null
            ClickToken.parseFrom(body)
        } catch (e: IllegalArgumentException) {
            null
        } catch (e: InvalidProtocolBufferException) {
            null
        }
    }

    private fun sign(body: ByteArray): ByteArray = Mac.getInstance(ALGORITHM).apply { init(key) }.doFinal(body)

    companion object {
        private const val ALGORITHM = "HmacSHA256"
        private val ENCODER = Base64.getUrlEncoder().withoutPadding()
        private val DECODER = Base64.getUrlDecoder()
    }
}
