#!/usr/bin/env bash
# kind 클러스터에서 부하를 주면서 장애를 넣고, 끝난 뒤 원장을 검증한다.
#   deploy/k8s/up.sh 로 먼저 배포해 둔다.
#   demo/chaos.sh            기본: 초당 200 서빙, 90초
#   RATE=300 demo/chaos.sh
#
# 넣는 장애
#   t=20s  biller 파드 하나 강제 종료(SIGKILL에 해당: 처리 중이던 배치는 오프셋 커밋 없이 사라진다)
#   t=40s  collector 롤링 재시작(부하 중 배포)
#   t=65s  남은 biller 파드 하나 강제 종료
#   끝난 뒤  파생 잔액(budget_day)을 직접 변조하고 재집계가 찾아 고치는지 확인
set -euo pipefail
cd "$(dirname "$0")/.."

export KUBECONFIG="${PWD}/deploy/k8s/.kubeconfig"
NS=adledger
RATE="${RATE:-200}"
DURATION="${DURATION:-90s}"
mkdir -p demo/out

log() { printf '\n[%s] %s\n' "$(date +%H:%M:%S)" "$*"; }
k() { kubectl -n "${NS}" "$@"; }

log "시작 상태"
k get pods,hpa --no-headers

log "부하 시작: 초당 ${RATE} 서빙, ${DURATION}"
k6 run --no-usage-report --quiet -e RATE="${RATE}" -e DURATION="${DURATION}" demo/load.js > demo/out/load.log 2>&1 &
load_pid=$!

sleep 20
victim="$(k get pods -l app=biller -o name | head -1)"
log "biller 강제 종료: ${victim}"
k delete "${victim}" --grace-period=0 --force > /dev/null 2>&1

sleep 20
log "collector 롤링 재시작"
k rollout restart deployment/collector > /dev/null

sleep 25
victim="$(k get pods -l app=biller --field-selector=status.phase=Running -o name | tail -1)"
log "biller 강제 종료: ${victim}"
k delete "${victim}" --grace-period=0 --force > /dev/null 2>&1

wait "${load_pid}" || true
log "부하 종료"
grep -E "t= *[0-9]+s|서빙|클릭|HTTP" demo/out/load.log | sed -E 's/^time="[^"]*" level=info msg="//; s/" source=console$//'

log "부하 직후 상태 (HPA 복제본 수, 재시작 횟수)"
k get hpa --no-headers
k get pods --no-headers
k rollout status deployment/collector --timeout=180s > /dev/null
k rollout status deployment/biller --timeout=180s > /dev/null

log "원장 검증"
k6 run --no-usage-report --quiet demo/verify.js 2>&1 | sed -E 's/^time="[^"]*" level=info msg="//; s/" source=console$//' | grep -vE '^\s*$|█|EXECUTION|HTTP|NETWORK|iteration|vus|data_|http_req'

log "파생 잔액 변조: 과금액이 있는 캠페인 2개의 spent_krw를 77원씩 줄인다"
k exec deployment/postgres -- psql -U adledger -d adledger -q -c \
  "UPDATE budget_day SET spent_krw = spent_krw - 77 WHERE (campaign_id, budget_date) IN (SELECT campaign_id, budget_date FROM budget_day WHERE spent_krw >= 77 ORDER BY campaign_id DESC LIMIT 2)"

log "재집계"
k6 run --no-usage-report --quiet -e EXPECT_DRIFT=2 demo/verify.js 2>&1 | sed -E 's/^time="[^"]*" level=info msg="//; s/" source=console$//' | grep -vE '^\s*$|█|EXECUTION|HTTP|NETWORK|iteration|vus|data_|http_req'
