// 부하 시나리오: 서빙 → 일부는 클릭 → 클릭의 일부는 같은 주소로 재전송(중복).
//
//   k6 run --no-usage-report demo/load.js
//   k6 run --no-usage-report -e RATE=300 -e DURATION=90s demo/load.js
//
// 끝나면 demo/out/load-summary.json에 "수락된 클릭 수" 등을 남긴다. demo/verify.js가 이 값을 원장과 대조한다.
import http from 'k6/http';
import { sleep } from 'k6';
import { Counter } from 'k6/metrics';

const BILLER = __ENV.BILLER || 'http://localhost:8081';
const COLLECTOR = __ENV.COLLECTOR || 'http://localhost:8080';
const RATE = Number(__ENV.RATE || 200); // 초당 서빙 요청 수
const DURATION = __ENV.DURATION || '90s';
const CLICK_RATE = Number(__ENV.CLICK_RATE || 0.3); // 노출 가운데 클릭으로 이어지는 비율
const RESEND_RATE = Number(__ENV.RESEND_RATE || 0.25); // 클릭 가운데 같은 주소로 한 번 더 보내는 비율
const USERS = Number(__ENV.USERS || 5000);

const served = new Counter('ads_served');
const noFill = new Counter('ads_no_fill');
const clickRequests = new Counter('click_requests');
const clickResends = new Counter('click_resends');
const clicksAccepted = new Counter('clicks_accepted'); // 한 번이라도 302를 받은 클릭(중복 제외)
const clicksRejected = new Counter('clicks_rejected'); // 끝내 302를 받지 못한 클릭
const requestErrors = new Counter('request_errors'); // 5xx 또는 연결 실패

export const options = {
  scenarios: {
    traffic: {
      executor: 'constant-arrival-rate',
      rate: RATE,
      timeUnit: '1s',
      duration: DURATION,
      preAllocatedVUs: 100,
      maxVUs: 600,
    },
    // 5초마다 캠페인별 소진 현황을 찍어 시간에 따른 변화를 본다.
    sampler: {
      executor: 'constant-vus',
      vus: 1,
      duration: DURATION,
      exec: 'sample',
    },
  },
};

function post(url, body) {
  const response = http.post(url, JSON.stringify(body), { headers: { 'Content-Type': 'application/json' } });
  if (response.status >= 300) throw new Error(`${url} → ${response.status} ${response.body}`);
  return response.json();
}

export function setup() {
  // 이전 실행에서 남은 캠페인이 트래픽을 나눠 가져가면 이번 실행만 따로 셀 수 없다. 먼저 모두 멈춘다.
  for (const campaign of http.get(`${BILLER}/v1/campaigns`).json()) {
    if (campaign.status === 'ACTIVE') {
      http.patch(`${BILLER}/v1/campaigns/${campaign.id}`, JSON.stringify({ status: 'PAUSED' }), { headers: { 'Content-Type': 'application/json' } });
    }
  }
  const advertiser = post(`${BILLER}/v1/advertisers`, { name: `load ${new Date().toISOString()}` });
  const now = Date.now();
  const flightEnd = new Date(now + 120_000).toISOString(); // 부하 시간보다 조금 길게
  const base = { advertiserId: advertiser.id, landingUrl: 'https://example.com/landing' };
  const campaigns = [
    // 단가가 가장 높지만 유저당 2회만 노출한다.
    post(`${BILLER}/v1/campaigns`, { ...base, name: 'D 빈도 상한', cpcKrw: 120, dailyBudgetKrw: 5_000_000, frequencyCapPerDay: 2, pacingMode: 'ASAP' }),
    // 예산이 작아 금방 찬다. 한도가 지켜지는지와 초과 클릭이 0원으로 남는지를 본다.
    post(`${BILLER}/v1/campaigns`, { ...base, name: 'A 작은 예산', cpcKrw: 100, dailyBudgetKrw: 30_000, pacingMode: 'ASAP' }),
    // 2분 동안 고르게 쓴다. 소진이 시간에 비례해 오르는지를 본다.
    post(`${BILLER}/v1/campaigns`, { ...base, name: 'B 고른 소진', cpcKrw: 80, dailyBudgetKrw: 60_000, pacingMode: 'EVEN', endAt: flightEnd }),
    // 나머지 트래픽을 받는다.
    post(`${BILLER}/v1/campaigns`, { ...base, name: 'C 큰 예산', cpcKrw: 50, dailyBudgetKrw: 50_000_000, pacingMode: 'ASAP' }),
  ];
  sleep(3); // collector가 스냅숏을 가져갈 시간
  return { advertiserId: advertiser.id, campaignIds: campaigns.map((c) => c.id), startedAt: now };
}

export default function () {
  const user = `u${Math.floor(Math.random() * USERS)}`;
  const ad = http.get(`${COLLECTOR}/v1/ads?placementId=search-top&userId=${user}`, { tags: { name: 'serve' } });
  if (ad.status === 204) {
    noFill.add(1);
    return;
  }
  if (ad.status !== 200) {
    requestErrors.add(1);
    return;
  }
  served.add(1);
  if (Math.random() >= CLICK_RATE) return;

  const clickUrl = COLLECTOR + ad.json('clickUrl');
  const attempts = Math.random() < RESEND_RATE ? 2 : 1;
  let accepted = false;
  for (let i = 0; i < attempts; i++) {
    const click = http.get(clickUrl, { redirects: 0, tags: { name: 'click' } });
    clickRequests.add(1);
    if (i > 0) clickResends.add(1);
    if (click.status === 302) accepted = true;
    else requestErrors.add(1);
  }
  // 503을 받았다면 클라이언트는 다시 시도한다(Retry-After). 최대 3번.
  for (let retry = 0; !accepted && retry < 3; retry++) {
    sleep(1);
    const click = http.get(clickUrl, { redirects: 0, tags: { name: 'click' } });
    clickRequests.add(1);
    if (click.status === 302) accepted = true;
    else requestErrors.add(1);
  }
  (accepted ? clicksAccepted : clicksRejected).add(1);
}

export function sample(data) {
  const response = http.get(`${BILLER}/v1/campaigns`, { tags: { name: 'sample' } });
  if (response.status === 200) {
    const mine = response.json().filter((c) => data.campaignIds.includes(c.id));
    const elapsed = Math.round((Date.now() - data.startedAt) / 1000);
    const line = mine.map((c) => `${c.name.split(' ')[0]}=${c.today.spentKrw}/${c.today.limitKrw}`).join('  ');
    console.log(`t=${String(elapsed).padStart(3)}s  ${line}`);
  }
  sleep(5);
}

function count(data, name) {
  return data.metrics[name] ? data.metrics[name].values.count : 0;
}

export function handleSummary(data) {
  const duration = (name) => data.metrics[`http_req_duration{name:${name}}`];
  const summary = {
    campaignIds: data.setup_data.campaignIds,
    startedAt: data.setup_data.startedAt,
    rate: RATE,
    duration: DURATION,
    adsServed: count(data, 'ads_served'),
    adsNoFill: count(data, 'ads_no_fill'),
    clickRequests: count(data, 'click_requests'),
    clickResends: count(data, 'click_resends'),
    clicksAccepted: count(data, 'clicks_accepted'),
    clicksRejected: count(data, 'clicks_rejected'),
    requestErrors: count(data, 'request_errors'),
    httpRequests: count(data, 'http_reqs'),
    httpFailedRate: data.metrics.http_req_failed.values.rate,
    latencyMs: {
      p50: data.metrics.http_req_duration.values.med,
      p95: data.metrics.http_req_duration.values['p(95)'],
      max: data.metrics.http_req_duration.values.max,
    },
  };
  const text = [
    '',
    `서빙 ${summary.adsServed}건 (no-fill ${summary.adsNoFill}건)`,
    `클릭 요청 ${summary.clickRequests}건 = 서로 다른 클릭 ${summary.clicksAccepted + summary.clicksRejected}건 + 재전송 ${summary.clickResends}건 + 실패 후 재시도`,
    `수락된 클릭 ${summary.clicksAccepted}건, 끝내 실패한 클릭 ${summary.clicksRejected}건, 오류 응답 ${summary.requestErrors}건`,
    `HTTP ${summary.httpRequests}건, 실패율 ${(summary.httpFailedRate * 100).toFixed(3)}%, p50 ${summary.latencyMs.p50.toFixed(1)}ms, p95 ${summary.latencyMs.p95.toFixed(1)}ms`,
    '',
  ].join('\n');
  return { stdout: text, 'demo/out/load-summary.json': JSON.stringify(summary, null, 2) };
}
