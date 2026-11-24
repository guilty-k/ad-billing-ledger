package adledger.biller.settlement

import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Repository
import java.time.LocalDate

/**
 * "어느 날짜까지 정산을 마감했는가"를 가리키는 행 하나.
 *
 * 원장에 쓰는 트랜잭션은 공유 잠금으로 읽고, 마감 트랜잭션은 배타 잠금으로 잡는다.
 * - 쓰는 중인 트랜잭션이 있으면 마감이 그 커밋을 기다린다 → 마감 합계에서 빠지는 행이 없다.
 * - 마감이 진행 중이면 쓰기가 기다렸다가 새 마감일을 읽는다 → 마감된 날짜로 기록되는 행이 없다.
 */
@Repository
class SettlementCursor(private val jdbc: JdbcClient) {

    /** 원장에 쓰기 전에 부른다. 지금 기록하는 행이 귀속될 수 있는 가장 이른 정산일을 돌려준다. */
    fun firstOpenDateShared(): LocalDate =
        jdbc.sql("SELECT closed_through FROM settlement_cursor FOR SHARE")
            .query(LocalDate::class.java)
            .single()
            .plusDays(1)

    fun closedThroughExclusive(): LocalDate =
        jdbc.sql("SELECT closed_through FROM settlement_cursor FOR UPDATE")
            .query(LocalDate::class.java)
            .single()

    fun closedThrough(): LocalDate =
        jdbc.sql("SELECT closed_through FROM settlement_cursor")
            .query(LocalDate::class.java)
            .single()

    fun advance(closedThrough: LocalDate) {
        jdbc.sql("UPDATE settlement_cursor SET closed_through = :date")
            .param("date", closedThrough)
            .update()
    }
}
