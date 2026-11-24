package adledger.biller.ingest

import adledger.biller.support.BillingCalendar
import adledger.contracts.Topics
import adledger.contracts.events.v1.ImpressionEvent
import org.apache.kafka.clients.consumer.ConsumerRecord
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.kafka.annotation.KafkaListener
import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Transactional
import java.time.Instant

/**
 * 노출 수를 캠페인·날짜별로 더한다. 리포트용 근사값이다.
 * 과금과 달리 멱등 처리를 하지 않는다. 배치가 재전달되면 그만큼 더 세어질 수 있고, CTR 같은 지표에는 그 정도 오차를 허용한다.
 */
@Component
class ImpressionListener(
    private val jdbc: NamedParameterJdbcTemplate,
    private val calendar: BillingCalendar,
) {
    @Transactional
    @KafkaListener(id = "impression-counter", topics = [Topics.IMPRESSION], groupId = "biller.impression", batch = "true")
    fun onImpressions(records: List<ConsumerRecord<String, ByteArray>>) {
        val counts = records
            .mapNotNull { record -> runCatching { ImpressionEvent.parseFrom(record.value()) }.getOrNull() }
            .filter { it.campaignId > 0 && it.occurredAtMs > 0 }
            .groupingBy { it.campaignId to calendar.dateOf(Instant.ofEpochMilli(it.occurredAtMs)) }
            .eachCount()
        if (counts.isEmpty()) return

        // 행 잠금 순서를 고정한다.
        val params = counts.entries
            .sortedWith(compareBy({ it.key.first }, { it.key.second }))
            .map { (key, count) ->
                MapSqlParameterSource()
                    .addValue("campaignId", key.first)
                    .addValue("date", key.second)
                    .addValue("count", count)
            }
        jdbc.batchUpdate(
            """
            INSERT INTO impression_day (campaign_id, stat_date, impressions) VALUES (:campaignId, :date, :count)
            ON CONFLICT (campaign_id, stat_date) DO UPDATE SET impressions = impression_day.impressions + EXCLUDED.impressions
            """,
            params.toTypedArray(),
        )
    }
}
