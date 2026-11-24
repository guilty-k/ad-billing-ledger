package adledger.collector.support

import adledger.collector.campaign.CampaignCatalog
import adledger.contracts.Topics
import org.apache.kafka.clients.admin.NewTopic
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.boot.health.contributor.Health
import org.springframework.boot.health.contributor.HealthIndicator
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.kafka.config.TopicBuilder
import org.springframework.stereotype.Component

/**
 * 캠페인 스냅숏을 한 번이라도 받았는지. 준비 상태(readiness)에 포함한다.
 *
 * "받은 적이 있는가"만 보고 "지금 신선한가"는 보지 않는다. 스냅숏이 낡으면 서빙만 멈추면 되고,
 * 그 이유로 파드를 서비스에서 빼면 biller 장애가 클릭 수집 중단으로 번진다.
 */
@Component("campaignSnapshotHealthIndicator")
class CampaignSnapshotHealthIndicator(private val catalog: CampaignCatalog) : HealthIndicator {
    override fun health(): Health {
        val latest = catalog.latest() ?: return Health.outOfService().withDetail("reason", "no campaign snapshot yet").build()
        return Health.up()
            .withDetail("campaigns", latest.campaigns.size)
            .withDetail("receivedAt", latest.receivedAt.toString())
            .withDetail("fresh", catalog.fresh() != null)
            .build()
    }
}

@Configuration
@ConditionalOnProperty("adledger.topics.create", matchIfMissing = true)
class TopicConfig(private val properties: CollectorProperties) {
    @Bean
    fun clickTopic(): NewTopic = topic(Topics.CLICK)

    @Bean
    fun impressionTopic(): NewTopic = topic(Topics.IMPRESSION)

    private fun topic(name: String): NewTopic =
        TopicBuilder.name(name).partitions(properties.topics.partitions).replicas(properties.topics.replicas.toInt()).build()
}
