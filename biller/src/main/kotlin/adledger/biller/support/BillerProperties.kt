package adledger.biller.support

import org.springframework.boot.context.properties.ConfigurationProperties
import java.time.ZoneId

@ConfigurationProperties("adledger")
data class BillerProperties(
    /** 예산일·정산일을 자르는 시간대. */
    val zone: ZoneId = ZoneId.of("Asia/Seoul"),
)
