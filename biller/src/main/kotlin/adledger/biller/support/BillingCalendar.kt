package adledger.biller.support

import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.stereotype.Component
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneOffset

@Configuration
class ClockConfig {
    @Bean
    fun clock(): Clock = Clock.systemUTC()
}

/** 시각을 예산일·정산일(KST 날짜)로 바꾼다. 날짜 경계 규칙을 한곳에 둔다. */
@Component
class BillingCalendar(private val clock: Clock, private val properties: BillerProperties) {
    fun now(): Instant = clock.instant()

    fun today(): LocalDate = dateOf(now())

    fun dateOf(instant: Instant): LocalDate = instant.atZone(properties.zone).toLocalDate()
}

/** PostgreSQL JDBC는 Instant를 바로 받지 않는다. */
fun Instant.toOffset(): OffsetDateTime = atOffset(ZoneOffset.UTC)
