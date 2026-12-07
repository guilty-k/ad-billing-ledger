package adledger.biller

import adledger.biller.campaign.Campaign
import adledger.biller.ingest.DeadLetterPublisher
import adledger.biller.invalidclick.InvalidClickService
import adledger.biller.support.IntegrationTest
import adledger.contracts.Topics
import adledger.contracts.events.v1.ClickEvent
import adledger.contracts.events.v1.ImpressionEvent
import com.google.protobuf.ByteString
import com.google.protobuf.UnknownFieldSet
import org.apache.kafka.clients.admin.AdminClient
import org.apache.kafka.clients.admin.OffsetSpec
import org.apache.kafka.clients.consumer.ConsumerConfig
import org.apache.kafka.clients.consumer.KafkaConsumer
import org.apache.kafka.clients.consumer.OffsetAndMetadata
import org.apache.kafka.common.TopicPartition
import org.apache.kafka.common.serialization.ByteArrayDeserializer
import org.apache.kafka.common.serialization.StringDeserializer
import org.assertj.core.api.Assertions.assertThat
import org.awaitility.Awaitility.await
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.kafka.config.KafkaListenerEndpointRegistry
import org.springframework.kafka.core.KafkaAdmin
import org.springframework.kafka.core.KafkaTemplate
import java.time.Duration
import java.util.UUID
import java.util.concurrent.TimeUnit

/** 실제 Kafka에 메시지를 발행해 컨슈머부터 원장까지 확인한다. */
class ClickPipelineTest : IntegrationTest() {
    @Autowired
    lateinit var kafka: KafkaTemplate<String, ByteArray>

    @Autowired
    lateinit var kafkaAdmin: KafkaAdmin

    @Autowired
    lateinit var invalidClicks: InvalidClickService

    @Autowired
    lateinit var listeners: KafkaListenerEndpointRegistry

    @Test
    fun `중복이 섞여 발행된 클릭을 한 번씩만 과금한다`() {
        val campaign = campaign(cpcKrw = 100, dailyBudgetKrw = 1_000_000)
        val events = List(300) { clickEvent(campaign) }

        // 모든 클릭을 세 번씩, 순서를 섞어 보낸다(클라이언트 재시도·프로듀서 재전송).
        publish((events + events + events).shuffled())

        await().atMost(Duration.ofSeconds(30)).untilAsserted { assertThat(ledgerCount(campaign)).isEqualTo(300) }
        awaitNoLag()
        assertThat(ledgerCount(campaign)).isEqualTo(300)
        assertThat(spent(campaign)).isEqualTo(30_000)
        assertInvariantsHold()
    }

    @Test
    fun `토픽으로 들어온 클릭의 사용자와 기기가 판정 재료로 남아 반복 클릭이 취소된다`() {
        val campaign = campaign(cpcKrw = 100, dailyBudgetKrw = 1_000_000)
        // 같은 사용자가 같은 시각에 서로 다른 노출 세 개를 클릭했다. event_id가 달라 멱등 처리로는 걸러지지 않는다.
        publish(List(3) { clickEvent(campaign).toBuilder().setDeviceType("mobile").build() })
        await().atMost(Duration.ofSeconds(30)).untilAsserted { assertThat(ledgerCount(campaign)).isEqualTo(3) }

        val run = invalidClicks.scan()

        assertThat(run.reversed).isEqualTo(2)
        assertThat(spent(campaign)).isEqualTo(100)
        assertThat(jdbc.sql("SELECT DISTINCT user_id || '/' || device_type FROM click_trace").query(String::class.java).list())
            .containsExactly("user-1/mobile")
        assertInvariantsHold()
    }

    @Test
    fun `오프셋이 커밋되지 않은 채 컨슈머가 재시작해 전부 다시 읽어도 원장은 그대로다`() {
        val campaign = campaign(cpcKrw = 100, dailyBudgetKrw = 15_000)
        publish(List(200) { clickEvent(campaign) })
        await().atMost(Duration.ofSeconds(30)).untilAsserted { assertThat(ledgerCount(campaign)).isEqualTo(200) }
        awaitNoLag()
        val spentBefore = spent(campaign)

        // "DB 커밋 뒤, 오프셋 커밋 전에 죽었다"를 가장 나쁜 형태로 재현한다: 컨슈머 그룹 오프셋을 처음으로 되돌린다.
        val container = listeners.getListenerContainer("click-biller")!!
        container.stop()
        rewindToBeginning(GROUP, Topics.CLICK)
        container.start()

        awaitNoLag()
        assertThat(ledgerCount(campaign)).isEqualTo(200)
        assertThat(spentBefore).isEqualTo(15_000) // 150건 과금, 50건은 한도 초과
        assertThat(spent(campaign)).isEqualTo(spentBefore)
        assertInvariantsHold()
    }

    @Test
    fun `처리할 수 없는 메시지는 사유와 함께 DLT로 보내고 뒤따르는 클릭은 계속 처리한다`() {
        val campaign = campaign(cpcKrw = 100)
        val marker = UUID.randomUUID().toString()
        val malformed = byteArrayOf(0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte())
        val missingEventId = clickEvent(campaign).toBuilder().clearEventId().build()
        val unknownCampaign = clickEvent(campaign).toBuilder().setCampaignId(987_654_321).build()
        val zeroPrice = clickEvent(campaign).toBuilder().setPriceKrw(0).build()

        send("$marker-malformed", malformed)
        send("$marker-missing", missingEventId.toByteArray())
        send("$marker-unknown", unknownCampaign.toByteArray())
        send("$marker-price", zeroPrice.toByteArray())
        publish(List(10) { clickEvent(campaign) })

        await().atMost(Duration.ofSeconds(30)).untilAsserted { assertThat(ledgerCount(campaign)).isEqualTo(10) }
        val dead = readDeadLetters { it.startsWith(marker) }
        assertThat(dead).containsExactlyInAnyOrderEntriesOf(
            mapOf(
                "$marker-malformed" to "MALFORMED_PROTOBUF",
                "$marker-missing" to "MISSING_EVENT_ID",
                "$marker-unknown" to "UNKNOWN_CAMPAIGN",
                "$marker-price" to "NON_POSITIVE_PRICE",
            ),
        )
        assertInvariantsHold()
    }

    @Test
    fun `DB가 실패하는 동안에는 건너뛰지 않고 재시도해서 복구된 뒤 한 번만 반영한다`() {
        val campaign = campaign(cpcKrw = 100)
        awaitNoLag()
        // 원장 표를 잠깐 없애 과금 트랜잭션이 실패하게 만든다.
        jdbc.sql("ALTER TABLE ledger_entry RENAME TO ledger_entry_offline").update()
        try {
            publish(List(20) { clickEvent(campaign) })
            // 재시도가 몇 번 돌 시간을 준다. 그동안 오프셋은 커밋되지 않아야 한다.
            Thread.sleep(2_500)
            assertThat(lag(GROUP, Topics.CLICK)).isEqualTo(20)
        } finally {
            jdbc.sql("ALTER TABLE ledger_entry_offline RENAME TO ledger_entry").update()
        }

        await().atMost(Duration.ofSeconds(30)).untilAsserted { assertThat(ledgerCount(campaign)).isEqualTo(20) }
        awaitNoLag()
        assertThat(spent(campaign)).isEqualTo(2_000)
        assertInvariantsHold()
    }

    @Test
    fun `필드가 추가되기 전·후·그보다 새로운 프로듀서의 이벤트가 섞여 있어도 모두 한 번씩 과금한다`() {
        val campaign = campaign(cpcKrw = 100)
        // ① device_type이 생기기 전의 프로듀서: 필드가 아예 실리지 않는다(기준선 0001과 같은 바이트 모양).
        val old = List(10) { clickEvent(campaign) }
        // ② 지금의 프로듀서: device_type을 채운다.
        val current = List(10) { clickEvent(campaign).toBuilder().setDeviceType("mobile").build() }
        // ③ 이 컨슈머보다 새로운 프로듀서: 아직 모르는 20번 필드를 보낸다.
        val unknownField = UnknownFieldSet.newBuilder()
            .addField(20, UnknownFieldSet.Field.newBuilder().addLengthDelimited(ByteString.copyFromUtf8("future")).build())
            .build()
        val newer = List(10) { clickEvent(campaign).toBuilder().setDeviceType("desktop").setUnknownFields(unknownField).build() }
        assertThat(old.first().toByteArray().size).isLessThan(current.first().toByteArray().size)

        publish((old + current + newer).shuffled())

        await().atMost(Duration.ofSeconds(30)).untilAsserted { assertThat(ledgerCount(campaign, "CHARGE")).isEqualTo(30) }
        assertThat(spent(campaign)).isEqualTo(3_000)
        assertThat(readDeadLetters(wait = Duration.ofSeconds(3)) { it == campaign.id.toString() }).isEmpty()
        assertInvariantsHold()
    }

    @Test
    fun `노출 이벤트를 캠페인·날짜별로 센다`() {
        val campaign = campaign()
        repeat(7) {
            val event = ImpressionEvent.newBuilder()
                .setImpressionId(UUID.randomUUID().toString())
                .setCampaignId(campaign.id)
                .setAdvertiserId(campaign.advertiserId)
                .setUserId("user-$it")
                .setPlacementId("search-top")
                .setPriceKrw(campaign.cpcKrw)
                .setOccurredAtMs(clock.millis())
                .build()
            kafka.send(Topics.IMPRESSION, campaign.id.toString(), event.toByteArray())
        }
        kafka.flush()

        await().atMost(Duration.ofSeconds(30)).untilAsserted {
            val impressions = jdbc.sql("SELECT COALESCE(SUM(impressions), 0) FROM impression_day WHERE campaign_id = :id AND stat_date = :date")
                .param("id", campaign.id)
                .param("date", TODAY)
                .query(Long::class.java)
                .single()
            assertThat(impressions).isEqualTo(7)
        }
    }

    private fun clickEvent(campaign: Campaign): ClickEvent {
        val impressionId = UUID.randomUUID().toString()
        return ClickEvent.newBuilder()
            .setEventId("clk_$impressionId")
            .setImpressionId(impressionId)
            .setCampaignId(campaign.id)
            .setAdvertiserId(campaign.advertiserId)
            .setUserId("user-1")
            .setPriceKrw(campaign.cpcKrw)
            .setOccurredAtMs(clock.millis())
            .setPlacementId("search-top")
            .build()
    }

    private fun publish(events: List<ClickEvent>) {
        events.forEach { kafka.send(Topics.CLICK, it.campaignId.toString(), it.toByteArray()) }
        kafka.flush()
    }

    private fun send(key: String, value: ByteArray) {
        kafka.send(Topics.CLICK, key, value).get(10, TimeUnit.SECONDS)
    }

    private fun awaitNoLag() {
        await().atMost(Duration.ofSeconds(30)).untilAsserted { assertThat(lag(GROUP, Topics.CLICK)).isZero() }
    }

    /** 컨슈머 그룹이 아직 커밋하지 않은 메시지 수. */
    private fun lag(group: String, topic: String): Long = admin { admin ->
        val partitions = admin.describeTopics(listOf(topic)).allTopicNames().get().getValue(topic).partitions()
            .map { TopicPartition(topic, it.partition()) }
        val end = admin.listOffsets(partitions.associateWith { OffsetSpec.latest() }).all().get()
        val committed = admin.listConsumerGroupOffsets(group).partitionsToOffsetAndMetadata().get()
        partitions.sumOf { end.getValue(it).offset() - (committed[it]?.offset() ?: 0) }
    }

    private fun rewindToBeginning(group: String, topic: String) = admin { admin ->
        val partitions = admin.describeTopics(listOf(topic)).allTopicNames().get().getValue(topic).partitions()
            .map { TopicPartition(topic, it.partition()) }
        // 컨테이너를 멈춘 직후에는 그룹이 아직 비지 않았을 수 있다.
        await().atMost(Duration.ofSeconds(20)).ignoreExceptions().untilAsserted {
            admin.alterConsumerGroupOffsets(group, partitions.associateWith { OffsetAndMetadata(0) }).all().get()
        }
    }

    /** DLT를 처음부터 읽어 키 → 사유 헤더를 모은다. */
    private fun readDeadLetters(wait: Duration = Duration.ofSeconds(20), keyFilter: (String) -> Boolean): Map<String, String> {
        val properties = kafkaAdmin.configurationProperties + mapOf(
            ConsumerConfig.GROUP_ID_CONFIG to "test-${UUID.randomUUID()}",
            ConsumerConfig.AUTO_OFFSET_RESET_CONFIG to "earliest",
            ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG to StringDeserializer::class.java,
            ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG to ByteArrayDeserializer::class.java,
        )
        val found = HashMap<String, String>()
        KafkaConsumer<String, ByteArray>(properties).use { consumer ->
            consumer.subscribe(listOf(Topics.CLICK_DLT))
            val deadline = System.nanoTime() + wait.toNanos()
            while (found.size < 4 && System.nanoTime() < deadline) {
                consumer.poll(Duration.ofMillis(300)).forEach { record ->
                    val key = record.key() ?: return@forEach
                    if (keyFilter(key)) {
                        found[key] = String(record.headers().lastHeader(DeadLetterPublisher.HEADER_REASON).value())
                    }
                }
            }
        }
        return found
    }

    private fun <T> admin(block: (AdminClient) -> T): T =
        AdminClient.create(kafkaAdmin.configurationProperties).use(block)

    companion object {
        private const val GROUP = "biller.click"
    }
}
