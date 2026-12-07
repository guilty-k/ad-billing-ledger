package adledger.biller.ingest

import adledger.biller.ledger.ClickCharge
import adledger.contracts.events.v1.ClickEvent
import com.google.protobuf.InvalidProtocolBufferException
import org.apache.kafka.clients.consumer.ConsumerRecord
import java.time.Instant

sealed interface ParsedClick {
    data class Valid(val click: ClickCharge) : ParsedClick
    data class Invalid(val reason: String) : ParsedClick
}

/**
 * Kafka 레코드를 과금 입력으로 바꾼다.
 * proto3는 빠진 필드를 기본값으로 채우므로 "파싱 성공"만으로는 쓸 수 있는 이벤트인지 알 수 없다. 과금에 필요한 값은 직접 검사한다.
 */
object ClickEventParser {

    fun parse(record: ConsumerRecord<String, ByteArray>): ParsedClick {
        val bytes = record.value() ?: return ParsedClick.Invalid("EMPTY_PAYLOAD")
        val event = try {
            ClickEvent.parseFrom(bytes)
        } catch (e: InvalidProtocolBufferException) {
            return ParsedClick.Invalid("MALFORMED_PROTOBUF")
        }
        val problem = when {
            event.eventId.isBlank() -> "MISSING_EVENT_ID"
            event.eventId.length > 200 -> "EVENT_ID_TOO_LONG"
            event.campaignId <= 0 -> "MISSING_CAMPAIGN_ID"
            event.advertiserId <= 0 -> "MISSING_ADVERTISER_ID"
            event.priceKrw <= 0 -> "NON_POSITIVE_PRICE"
            event.occurredAtMs <= 0 -> "MISSING_OCCURRED_AT"
            else -> null
        }
        if (problem != null) return ParsedClick.Invalid(problem)
        return ParsedClick.Valid(
            ClickCharge(
                eventId = event.eventId,
                campaignId = event.campaignId,
                advertiserId = event.advertiserId,
                priceKrw = event.priceKrw,
                occurredAt = Instant.ofEpochMilli(event.occurredAtMs),
                partition = record.partition(),
                offset = record.offset(),
                userId = event.userId,
                deviceType = event.deviceType,
            ),
        )
    }
}
