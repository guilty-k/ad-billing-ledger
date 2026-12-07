// 부하가 끝난 뒤 "돈이 맞는가"를 확인한다. demo/load.js가 남긴 요약과 원장을 대조한다.
//
//   k6 run --no-usage-report --quiet demo/verify.js
//   k6 run --no-usage-report --quiet -e EXPECT_DRIFT=1 demo/verify.js   # 파생 잔액을 변조한 뒤: 재집계가 찾아 고치는지
import http from 'k6/http';
import { check, sleep } from 'k6';

const BILLER = __ENV.BILLER || 'http://localhost:8081';
const EXPECT_DRIFT = __ENV.EXPECT_DRIFT ? Number(__ENV.EXPECT_DRIFT) : null;
const load = JSON.parse(open('./out/load-summary.json'));

export const options = { vus: 1, iterations: 1, thresholds: { checks: ['rate==1'] } };

function invariants() {
  return http.get(`${BILLER}/v1/invariants`).json();
}

function recordedClicks() {
  return http
    .get(`${BILLER}/v1/campaigns`)
    .json()
    .filter((c) => load.campaignIds.includes(c.id))
    .reduce((sum, c) => sum + c.today.chargedClicks + c.today.unbilledClicks, 0);
}

/**
 * 컨슈머가 밀린 클릭을 다 처리할 때까지 기다린다.
 * 수락된 클릭 수만큼 원장에 쌓이고, 그 뒤 3초 동안 더 늘지 않으면 끝난 것으로 본다. 2분이 지나면 그만 기다린다.
 * (장애 주입 직후에는 컨슈머가 재시작·리밸런싱 중이라 잠깐 멈춰 보일 수 있다. 행 수가 그대로라는 것만으로는 판단하지 않는다.)
 */
function waitUntilDrained() {
  let last = -1;
  let stable = 0;
  for (let i = 0; i < 120 && stable < 3; i++) {
    const recorded = recordedClicks();
    stable = recorded === last && recorded >= load.clicksAccepted ? stable + 1 : 0;
    last = recorded;
    sleep(1);
  }
}

export default function () {
  waitUntilDrained();

  if (EXPECT_DRIFT !== null) {
    const before = invariants();
    const run = http.post(`${BILLER}/v1/reconciliations`, null).json();
    const after = invariants();
    console.log(`재집계 전 불변식 ok=${before.ok} → 재집계: 검사 ${run.checked}건, 드리프트 ${run.driftCount}건 → 재집계 후 불변식 ok=${after.ok}`);
    run.drifts.forEach((d) => console.log(`  ${d.kind} campaign=${d.campaignId} 원장 ${d.ledgerKrw}원 / 파생값 ${d.derivedKrw}원 → 보정 ${d.corrected}`));
    check(null, {
      '변조 직후에는 불변식이 깨져 있다': () => EXPECT_DRIFT === 0 || before.ok === false,
      '재집계가 변조한 건수만큼 찾아냈다': () => run.driftCount === EXPECT_DRIFT,
      '재집계 뒤 불변식 위반 0건': () => after.ok === true,
    });
    return;
  }

  // 무효 클릭 취소는 매분 도는 배치다. 검증 시점의 숫자가 배치 타이밍에 따라 달라지지 않도록 남은 분을 지금 처리하고,
  // 한 번 더 돌려 더 취소할 것이 없는지(멱등) 본다.
  const scan = http.post(`${BILLER}/v1/invalid-clicks/scans`, null).json();
  const rescan = http.post(`${BILLER}/v1/invalid-clicks/scans`, null).json();
  const scans = http.get(`${BILLER}/v1/invalid-clicks/scans?limit=100`).json().filter((r) => new Date(r.startedAt).getTime() >= load.startedAt);
  const reversedByRule = scans.reduce((sum, r) => sum + r.reversed, 0);
  const reversedKrwByRule = scans.reduce((sum, r) => sum + r.reversedKrw, 0);

  const report = invariants();
  const campaigns = http.get(`${BILLER}/v1/campaigns`).json().filter((c) => load.campaignIds.includes(c.id));
  let recorded = 0;
  let charged = 0;
  let unbilled = 0;
  let chargedKrw = 0;
  let overLimit = 0;
  let reversedKrw = 0;
  console.log('캠페인            한도        과금액      취소액    과금 클릭  무과금 클릭   노출');
  for (const c of campaigns) {
    const t = c.today;
    recorded += t.chargedClicks + t.unbilledClicks;
    charged += t.chargedClicks;
    unbilled += t.unbilledClicks;
    chargedKrw += t.spentKrw;
    reversedKrw += t.reversedKrw;
    if (t.spentKrw > t.limitKrw) overLimit++;
    console.log(
      `${c.name.padEnd(12)} ${String(t.limitKrw).padStart(10)} ${String(t.spentKrw).padStart(10)} ${String(t.reversedKrw).padStart(10)} ${String(t.chargedClicks).padStart(10)} ${String(t.unbilledClicks).padStart(10)} ${String(t.impressions).padStart(8)}`,
    );
  }
  console.log(`보낸 쪽: 수락된 클릭 ${load.clicksAccepted}건 (재전송 ${load.clickResends}건 포함 요청 ${load.clickRequests}건), 끝내 실패 ${load.clicksRejected}건`);
  console.log(`원장:    클릭 ${recorded}건 = 과금 ${charged}건 + 무과금 ${unbilled}건, 취소 뒤 과금액 ${chargedKrw}원`);
  console.log(`무효 클릭: 스캔 ${scans.length}회가 반복 클릭 ${reversedByRule}건, ${reversedKrwByRule}원을 취소했다 (검증 직전 스캔 ${scan.reversed}건, 재스캔 ${rescan.reversed}건)`);
  report.invariants.forEach((i) => console.log(`  [${i.ok ? 'OK' : '위반'}] ${i.description} (위반 ${i.violations}건)`));

  check(null, {
    '수락한 클릭은 모두 원장에 있다(유실 0)': () => recorded >= load.clicksAccepted,
    // 응답은 실패했지만 발행은 된 클릭이 있을 수 있어, 상한은 "수락 + 실패"다.
    '원장에 보낸 것보다 많은 클릭이 없다(중복 과금 0)': () => recorded <= load.clicksAccepted + load.clicksRejected,
    '모든 캠페인의 과금액이 한도 이하다': () => overLimit === 0,
    '원장 불변식 위반 0건': () => report.ok === true,
    '다시 스캔해도 더 취소할 무효 클릭이 없다': () => rescan.reversed === 0,
    '캠페인별 취소액 합계가 스캔이 취소한 금액과 같다': () => reversedKrw === reversedKrwByRule,
  });
}
