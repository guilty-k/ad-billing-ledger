package adledger.biller.ingest

import adledger.contracts.Topics
import org.apache.kafka.clients.consumer.ConsumerRecord
import org.apache.kafka.clients.producer.ProducerRecord
import org.slf4j.LoggerFactory
import org.springframework.kafka.core.KafkaTemplate
import org.springframework.stereotype.Component
import java.util.concurrent.TimeUnit

data class DeadLetter(val record: ConsumerRecord<String, ByteArray>, val reason: String)

/**
 * 처리할 수 없는 메시지를 DLT로 옮긴다. 원본 바이트와 헤더를 그대로 두고 사유와 원래 위치만 덧붙인다.
 * 브로커가 전부 받았다고 답할 때까지 기다린다. 실패하면 예외가 나가 배치가 다시 처리된다(DLT는 at-least-once).
 */
@Component
class DeadLetterPublisher(private val kafka: KafkaTemplate<String, ByteArray>) {
    private val log = LoggerFactory.getLogger(javaClass)

    fun publish(letters: List<DeadLetter>) {
        if (letters.isEmpty()) return
        val pending = letters.map { (record, reason) ->
            val out = ProducerRecord<String, ByteArray>(Topics.CLICK_DLT, null, record.key(), record.value(), record.headers())
            out.headers()
                .add(HEADER_REASON, reason.toByteArray())
                .add(HEADER_ORIGIN, "${record.topic()}-${record.partition()}@${record.offset()}".toByteArray())
            log.warn("dead-lettering {}-{}@{}: {}", record.topic(), record.partition(), record.offset(), reason)
            kafka.send(out)
        }
        pending.forEach { it.get(10, TimeUnit.SECONDS) }
    }

    companion object {
        const val HEADER_REASON = "x-dlt-reason"
        const val HEADER_ORIGIN = "x-dlt-origin"
    }
}
