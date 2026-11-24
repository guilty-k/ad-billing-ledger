package adledger.collector.support

import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

@ConfigurationProperties("adledger")
data class CollectorProperties(
    /** 예산일을 자르는 시간대. biller와 같아야 한다. */
    val zone: ZoneId = ZoneId.of("Asia/Seoul"),
    val clickToken: ClickToken,
    val campaigns: Campaigns = Campaigns(),
    val budget: Budget = Budget(),
    val click: Click = Click(),
    val topics: Topics = Topics(),
) {
    data class ClickToken(
        /** 클릭 토큰 서명 키. 기본값이 없다. 환경 변수(ADLEDGER_CLICK_TOKEN_SECRET)로 넣는다. */
        val secret: String,
        /** 노출 뒤 이 시간 안에 일어난 클릭만 과금한다. */
        val ttl: Duration = Duration.ofMinutes(30),
    ) {
        init {
            require(secret.length >= 32) { "adledger.click-token.secret은 32자 이상이어야 한다" }
        }
    }

    data class Campaigns(
        /** biller gRPC 주소 (host:port). */
        val target: String = "localhost:9090",
        val refreshEnabled: Boolean = true,
        val refreshInterval: Duration = Duration.ofSeconds(1),
        val callTimeout: Duration = Duration.ofMillis(800),
        /** 스냅숏이 이보다 낡으면 서빙을 멈춘다. 클릭 수집은 계속한다. */
        val maxStaleness: Duration = Duration.ofSeconds(60),
    )

    data class Budget(
        val refreshEnabled: Boolean = true,
        /** Redis 소진 카운터를 로컬로 복사해 오는 주기. */
        val refreshInterval: Duration = Duration.ofMillis(200),
        /** 로컬 복사본이 이보다 낡으면 서빙을 멈춘다. */
        val maxStaleness: Duration = Duration.ofSeconds(3),
    )

    data class Click(
        /** 브로커 ack를 기다리는 최대 시간. 넘기면 503으로 응답한다. */
        val publishTimeout: Duration = Duration.ofSeconds(2),
    )

    data class Topics(
        val create: Boolean = true,
        val partitions: Int = 6,
        val replicas: Short = 1,
    )
}

@Configuration
class ClockConfig {
    @Bean
    fun clock(): Clock = Clock.systemUTC()
}

fun Instant.toDate(zone: ZoneId): LocalDate = atZone(zone).toLocalDate()
