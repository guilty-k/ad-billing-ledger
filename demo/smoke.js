// 종단 흐름 확인: 캠페인 생성 → 서빙 → 클릭(같은 주소 재호출 포함) → 원장 → 불변식
//
//   k6 run --no-usage-report demo/smoke.js
//   k6 run --no-usage-report -e BILLER=http://localhost:8081 -e COLLECTOR=http://localhost:8080 demo/smoke.js
//
// 일 예산 1,000원에 클릭당 300원이라 3건까지만 과금되고, 그 뒤에는 서빙이 멈춰야 한다.
import http from 'k6/http';
import { check, fail, sleep } from 'k6';

const BILLER = __ENV.BILLER || 'http://localhost:8081';
const COLLECTOR = __ENV.COLLECTOR || 'http://localhost:8080';
const JSON_HEADERS = { headers: { 'Content-Type': 'application/json' } };

export const options = {
  vus: 1,
  iterations: 1,
  thresholds: { checks: ['rate==1'] },
};

function post(url, body) {
  const response = http.post(url, JSON.stringify(body), JSON_HEADERS);
  if (response.status >= 300) fail(`${url} → ${response.status} ${response.body}`);
  return response.json();
}

export default function () {
  const advertiser = post(`${BILLER}/v1/advertisers`, { name: 'smoke 광고주' });
  const campaign = post(`${BILLER}/v1/campaigns`, {
    advertiserId: advertiser.id,
    name: 'smoke 캠페인',
    cpcKrw: 300,
    dailyBudgetKrw: 1000,
    pacingMode: 'ASAP',
    landingUrl: 'https://example.com/landing',
  });
  console.log(`advertiser=${advertiser.id} campaign=${campaign.id}`);
  sleep(2.5); // collector가 스냅숏을 가져갈 시간(1초 주기)

  let clicked = 0;
  for (let i = 1; i <= 6; i++) {
    const ad = http.get(`${COLLECTOR}/v1/ads?placementId=search-top&userId=smoke-${i}`);
    if (ad.status === 204) {
      console.log(`serve#${i} → 204 ${ad.headers['X-No-Fill']}`);
    } else {
      const clickUrl = COLLECTOR + ad.json('clickUrl');
      const first = http.get(clickUrl, { redirects: 0 });
      const again = http.get(clickUrl, { redirects: 0 }); // 같은 클릭 재전송
      check(first, {
        '클릭은 302로 랜딩에 보낸다': (r) => r.status === 302 && r.headers['Location'] === 'https://example.com/landing',
      });
      check(again, { '같은 클릭 주소 재호출도 302': (r) => r.status === 302 });
      clicked++;
      console.log(`serve#${i} → 200 campaign=${ad.json('campaignId')} click=${first.status} again=${again.status}`);
    }
    sleep(0.6); // 소진 카운터가 로컬 복사본에 반영될 시간(200ms 주기)
  }
  sleep(2); // 컨슈머가 원장에 기록할 시간

  const ledger = http.get(`${BILLER}/v1/ledger?campaignId=${campaign.id}`).json();
  const charged = ledger.filter((e) => e.type === 'CHARGE');
  const today = http.get(`${BILLER}/v1/campaigns`).json().find((c) => c.id === campaign.id).today;
  const invariants = http.get(`${BILLER}/v1/invariants`).json();
  console.log(`clicked=${clicked} ledger=${ledger.length} charged=${charged.length} spent=${today.spentKrw}/${today.limitKrw} impressions=${today.impressions}`);
  console.log(`invariants ok=${invariants.ok} ${JSON.stringify(invariants.totals)}`);

  check(null, {
    '예산이 차서 서빙이 3건에서 멈췄다': () => clicked === 3,
    '클릭 1건은 원장에 한 행(재호출해도 늘지 않는다)': () => ledger.length === clicked,
    '과금 합계는 한도 이하': () => today.spentKrw <= today.limitKrw && today.spentKrw === 900,
    '노출 수가 집계됐다': () => today.impressions === clicked,
    '원장 불변식 위반 0건': () => invariants.ok === true,
  });
}
