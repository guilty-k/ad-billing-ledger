package adledger.biller.ingest

import adledger.biller.support.BillerProperties
import adledger.contracts.Topics
import org.apache.kafka.clients.admin.NewTopic
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.kafka.config.TopicBuilder
import org.springframework.kafka.listener.CommonErrorHandler
import org.springframework.kafka.listener.DefaultErrorHandler
import org.springframework.util.backoff.ExponentialBackOff

@Configuration
class KafkaConfig {

    /**
     * 리스너가 던지는 예외는 DB·브로커 장애 같은 일시적 실패뿐이다(깨진 메시지는 리스너가 직접 DLT로 보낸다).
     * 그래서 건너뛰지 않고 간격을 늘려 가며 같은 배치를 끝없이 다시 시도한다. 과금 이벤트는 버리지 않는다.
     */
    @Bean
    fun kafkaErrorHandler(): CommonErrorHandler =
        DefaultErrorHandler(ExponentialBackOff(500, 2.0).apply { maxInterval = 10_000 })

    @Configuration
    @ConditionalOnProperty("adledger.topics.create", matchIfMissing = true)
    class TopicConfig(private val properties: BillerProperties) {
        @Bean
        fun clickTopic(): NewTopic = topic(Topics.CLICK, properties.topics.partitions)

        @Bean
        fun impressionTopic(): NewTopic = topic(Topics.IMPRESSION, properties.topics.partitions)

        @Bean
        fun clickDeadLetterTopic(): NewTopic = topic(Topics.CLICK_DLT, 1)

        private fun topic(name: String, partitions: Int): NewTopic =
            TopicBuilder.name(name).partitions(partitions).replicas(properties.topics.replicas.toInt()).build()
    }
}
