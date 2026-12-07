package adledger.biller.api

import adledger.biller.invalidclick.InvalidClickRun
import adledger.biller.invalidclick.InvalidClickService
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController

@RestController
@RequestMapping("/v1/invalid-clicks")
class InvalidClickController(private val invalidClicks: InvalidClickService) {

    /** 지난 스캔 뒤에 들어온 클릭을 판정하고 무효 클릭의 과금을 취소한다. 여러 번 불러도 취소는 한 번이다. */
    @PostMapping("/scans")
    fun scan(): InvalidClickRun = invalidClicks.scan()

    @GetMapping("/scans")
    fun scans(@RequestParam(defaultValue = "10") limit: Int): List<InvalidClickRun> =
        invalidClicks.recent(limit.coerceIn(1, 100))
}
