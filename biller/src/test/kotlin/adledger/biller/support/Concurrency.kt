package adledger.biller.support

import java.util.concurrent.Callable
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** 작업들을 각자 스레드에서 같은 순간에 시작시키고 결과를 모은다. 예외는 그대로 던진다. */
fun <T> runConcurrently(tasks: List<() -> T>): List<T> {
    val start = CyclicBarrier(tasks.size)
    val pool = Executors.newFixedThreadPool(tasks.size)
    try {
        val futures = tasks.map { task ->
            pool.submit(
                Callable {
                    start.await(10, TimeUnit.SECONDS)
                    task()
                },
            )
        }
        return futures.map { it.get(60, TimeUnit.SECONDS) }
    } finally {
        pool.shutdownNow()
    }
}
