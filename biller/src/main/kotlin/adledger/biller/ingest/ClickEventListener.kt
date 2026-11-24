package adledger.biller.ingest

import adledger.biller.ledger.BillingService
import adledger.biller.ledger.ClickCharge
import adledger.contracts.Topics
import io.micrometer.core.instrument.MeterRegistry
import org.apache.kafka.clients.consumer.ConsumerRecord
import org.springframework.kafka.annotation.KafkaListener
import org.springframework.stereotype.Component

/**
 * 클릭 토픽을 배치로 읽어 원장에 기록한다.
 *
 * 순서: ① DB 트랜잭션 커밋 → ② DLT 발행 → ③ 오프셋 커밋(리스너가 정상 반환하면 컨테이너가 한다).
 * 어느 단계에서 죽어도 오프셋이 커밋되지 않았으므로 같은 배치가 다시 온다. 원장이 멱등이라 다시 처리해도 결과가 같다.
 * Kafka의 exactly-once는 외부 DB 쓰기까지 묶어 주지 않으므로, at-least-once 전달 + 멱등 컨슈머로 "결과가 한 번"을 만든다.
 */
@Component
class ClickEventListener(
    private val billing: BillingService,
    private val deadLetters: DeadLetterPublisher,
    private val meters: MeterRegistry,
) {
    @KafkaListener(id = "click-biller", topics = [Topics.CLICK], groupId = "biller.click", batch = "true")
    fun onClicks(records: List<ConsumerRecord<String, ByteArray>>) {
        val dead = ArrayList<DeadLetter>()
        val clicks = ArrayList<ClickCharge>(records.size)
        val origin = HashMap<Pair<Int, Long>, ConsumerRecord<String, ByteArray>>()

        for (record in records) {
            when (val parsed = ClickEventParser.parse(record)) {
                is ParsedClick.Valid -> {
                    clicks += parsed.click
                    origin[record.partition() to record.offset()] = record
                }
                is ParsedClick.Invalid -> dead += DeadLetter(record, parsed.reason)
            }
        }

        val outcome = billing.recordClicks(clicks)

        outcome.rejected.forEach { (click, reason) ->
            dead += DeadLetter(origin.getValue(click.partition!! to click.offset!!), reason)
        }
        deadLetters.publish(dead)

        count("charged", outcome.charged)
        count("unbilled", outcome.unbilled)
        count("duplicate", outcome.duplicates)
        count("dead_lettered", dead.size)
        meters.counter("adledger.charged.krw").increment(outcome.chargedKrw.toDouble())
    }

    private fun count(outcome: String, n: Int) {
        if (n > 0) meters.counter("adledger.clicks", "outcome", outcome).increment(n.toDouble())
    }
}
