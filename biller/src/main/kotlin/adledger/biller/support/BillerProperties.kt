package adledger.biller.support

import org.springframework.boot.context.properties.ConfigurationProperties
import java.time.Duration
import java.time.ZoneId

@ConfigurationProperties("adledger")
data class BillerProperties(
    /** 예산일·정산일을 자르는 시간대. */
    val zone: ZoneId = ZoneId.of("Asia/Seoul"),
    val topics: Topics = Topics(),
    val jobs: Jobs = Jobs(),
    val invalidClicks: InvalidClicks = InvalidClicks(),
) {
    data class InvalidClicks(
        /** 매분 도는 자동 취소를 켤지. 꺼도 API로는 실행할 수 있다. */
        val enabled: Boolean = true,
        /** 같은 캠페인·같은 사용자의 직전 클릭과 이 간격 이내면 무효로 본다. */
        val window: Duration = Duration.ofSeconds(60),
    )

    data class Topics(
        /** 로컬·데모에서는 앱이 토픽을 만든다. 운영에서는 끄고 토픽을 따로 프로비저닝한다. */
        val create: Boolean = true,
        val partitions: Int = 6,
        val replicas: Short = 1,
    )

    data class Jobs(
        /** 정산 마감·재집계 스케줄을 켤지. 테스트에서는 끈다. */
        val enabled: Boolean = true,
        /** 재집계가 매번 다시 훑는 최근 일수. */
        val reconcileDays: Long = 3,
    )
}
