package adledger.collector

import adledger.collector.campaign.Pacing
import adledger.collector.serving.PacingPolicy
import adledger.collector.support.Fixtures
import adledger.collector.support.Fixtures.KST
import adledger.collector.support.Fixtures.MIDNIGHT
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.time.Duration

class PacingPolicyTest {

    @Test
    fun `하루 종일 집행하는 캠페인은 시간에 비례해 예산이 쌓인다`() {
        val campaign = Fixtures.campaign(dailyBudgetKrw = 24_000, pacing = Pacing.EVEN)

        assertThat(PacingPolicy.accruedKrw(campaign, MIDNIGHT, KST)).isEqualTo(0)
        assertThat(PacingPolicy.accruedKrw(campaign, MIDNIGHT.plus(Duration.ofHours(6)), KST)).isEqualTo(6_000)
        assertThat(PacingPolicy.accruedKrw(campaign, MIDNIGHT.plus(Duration.ofHours(12)), KST)).isEqualTo(12_000)
        assertThat(PacingPolicy.accruedKrw(campaign, MIDNIGHT.plus(Duration.ofHours(24)).minusMillis(1), KST)).isEqualTo(23_999)
    }

    @Test
    fun `낮에 시작한 캠페인은 자정이 아니라 시작 시각부터 쌓인다`() {
        // 18시에 시작해 자정까지 6시간 동안 6,000원을 쓴다.
        val start = MIDNIGHT.plus(Duration.ofHours(18))
        val campaign = Fixtures.campaign(dailyBudgetKrw = 6_000, pacing = Pacing.EVEN, startAt = start)

        assertThat(PacingPolicy.accruedKrw(campaign, start.minusSeconds(1), KST)).isEqualTo(0)
        assertThat(PacingPolicy.accruedKrw(campaign, start.plus(Duration.ofHours(3)), KST)).isEqualTo(3_000)
    }

    @Test
    fun `오늘 끝나는 캠페인은 종료 시각까지 예산을 다 쓰도록 쌓인다`() {
        // 자정부터 10분 동안만 집행한다.
        val campaign = Fixtures.campaign(dailyBudgetKrw = 10_000, pacing = Pacing.EVEN, startAt = MIDNIGHT, endAt = MIDNIGHT.plus(Duration.ofMinutes(10)))

        assertThat(PacingPolicy.accruedKrw(campaign, MIDNIGHT.plus(Duration.ofMinutes(5)), KST)).isEqualTo(5_000)
        assertThat(PacingPolicy.accruedKrw(campaign, MIDNIGHT.plus(Duration.ofMinutes(10)), KST)).isEqualTo(10_000)
    }

    @Test
    fun `소진이 쌓인 예산을 앞서가면 따라잡을 때까지 서빙하지 않는다`() {
        val campaign = Fixtures.campaign(cpcKrw = 100, dailyBudgetKrw = 24_000, pacing = Pacing.EVEN)
        val sixAm = MIDNIGHT.plus(Duration.ofHours(6)) // 쌓인 예산 6,000원, 여유 240원(일 예산의 1%)

        assertThat(PacingPolicy.allows(campaign, spentKrw = 6_000, sixAm, KST)).isTrue()
        assertThat(PacingPolicy.allows(campaign, spentKrw = 6_140, sixAm, KST)).isTrue()
        assertThat(PacingPolicy.allows(campaign, spentKrw = 6_141, sixAm, KST)).isFalse()
        // 한 시간 뒤에는 1,000원이 더 쌓여 다시 서빙된다.
        assertThat(PacingPolicy.allows(campaign, spentKrw = 6_141, sixAm.plus(Duration.ofHours(1)), KST)).isTrue()
    }

    @Test
    fun `집행을 막 시작해도 첫 클릭은 나갈 수 있다`() {
        val campaign = Fixtures.campaign(cpcKrw = 500, dailyBudgetKrw = 10_000, pacing = Pacing.EVEN)

        assertThat(PacingPolicy.allows(campaign, spentKrw = 0, MIDNIGHT, KST)).isTrue()
        assertThat(PacingPolicy.allows(campaign, spentKrw = 500, MIDNIGHT, KST)).isFalse()
    }

    @Test
    fun `ASAP은 속도를 조절하지 않는다`() {
        val campaign = Fixtures.campaign(dailyBudgetKrw = 24_000, pacing = Pacing.ASAP)

        assertThat(PacingPolicy.allows(campaign, spentKrw = 23_000, MIDNIGHT, KST)).isTrue()
    }

    @Test
    fun `고르게 쓰면 하루 동안 소진이 목표선을 따라간다`() {
        // 클릭이 충분히 많이 들어온다고 가정하고(서빙되면 곧 클릭), 1분마다 최대 20건씩 서빙을 시도한다.
        val campaign = Fixtures.campaign(cpcKrw = 100, dailyBudgetKrw = 144_000, pacing = Pacing.EVEN)
        var spent = 0L
        val spentAtHour = HashMap<Int, Long>()
        for (minute in 0 until 24 * 60) {
            val now = MIDNIGHT.plus(Duration.ofMinutes(minute.toLong()))
            repeat(20) {
                if (spent + campaign.cpcKrw <= campaign.dailyBudgetKrw && PacingPolicy.allows(campaign, spent, now, KST)) spent += campaign.cpcKrw
            }
            if (minute % 60 == 59) spentAtHour[minute / 60 + 1] = spent
        }

        // 매시 정각의 소진액이 목표(시간당 6,000원)에서 여유(1,440원) 이상 벗어나지 않는다.
        for (hour in 1..24) {
            assertThat(spentAtHour.getValue(hour)).isBetween(hour * 6_000L - 1_440, hour * 6_000L + 1_440)
        }
        assertThat(spent).isBetween(142_000L, 144_000L)
    }
}
