package adledger.biller.support

import org.springframework.boot.context.properties.ConfigurationProperties
import java.time.ZoneId

@ConfigurationProperties("adledger")
data class BillerProperties(
    /** 예산일·정산일을 자르는 시간대. */
    val zone: ZoneId = ZoneId.of("Asia/Seoul"),
    val jobs: Jobs = Jobs(),
) {
    data class Jobs(
        /** 정산 마감·재집계 스케줄을 켤지. 테스트에서는 끈다. */
        val enabled: Boolean = true,
        /** 재집계가 매번 다시 훑는 최근 일수. */
        val reconcileDays: Long = 3,
    )
}
