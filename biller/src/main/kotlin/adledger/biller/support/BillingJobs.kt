package adledger.biller.support

import adledger.biller.reconciliation.ReconciliationService
import adledger.biller.settlement.SettlementService
import org.slf4j.LoggerFactory
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component
import javax.sql.DataSource

/**
 * 정산 마감과 재집계 스케줄.
 * 인스턴스가 여러 개여도 한 번만 돌도록 PostgreSQL advisory lock으로 건너뛴다.
 * (마감은 커서 잠금과 유니크 제약으로, 재집계는 행 잠금 뒤 재확인으로 중복 실행에도 안전하다. 잠금은 헛일을 줄이는 용도다.)
 */
@Component
@ConditionalOnProperty("adledger.jobs.enabled", matchIfMissing = true)
class BillingJobs(
    private val settlements: SettlementService,
    private val reconciliation: ReconciliationService,
    private val calendar: BillingCalendar,
    private val properties: BillerProperties,
    private val dataSource: DataSource,
) {
    private val log = LoggerFactory.getLogger(javaClass)

    /** 매일 00:10(KST)에 전날까지 마감한다. */
    @Scheduled(cron = "0 10 0 * * *", zone = "\${adledger.zone:Asia/Seoul}")
    fun closeYesterday() = exclusively(LOCK_SETTLEMENT) {
        val result = settlements.closeThrough(calendar.today().minusDays(1))
        log.info("settlement closed through {} ({} rows)", result.closedThrough, result.settlements.size)
    }

    /** 매시 30분에 최근 며칠을 재집계한다. */
    @Scheduled(cron = "0 30 * * * *", zone = "\${adledger.zone:Asia/Seoul}")
    fun reconcileRecentDays() = exclusively(LOCK_RECONCILIATION) {
        val today = calendar.today()
        val run = reconciliation.run(today.minusDays(properties.jobs.reconcileDays), today)
        log.info("reconciliation run {} checked {} budget day(s), drift {}", run.id, run.checked, run.driftCount)
    }

    private fun exclusively(lockId: Long, job: () -> Unit) {
        dataSource.connection.use { connection ->
            val acquired = connection.prepareStatement("SELECT pg_try_advisory_lock(?)").use { statement ->
                statement.setLong(1, lockId)
                statement.executeQuery().use { it.next() && it.getBoolean(1) }
            }
            if (!acquired) return
            try {
                job()
            } finally {
                connection.prepareStatement("SELECT pg_advisory_unlock(?)").use { statement ->
                    statement.setLong(1, lockId)
                    statement.execute()
                }
            }
        }
    }

    companion object {
        private const val LOCK_SETTLEMENT = 7_301L
        private const val LOCK_RECONCILIATION = 7_302L
    }
}
