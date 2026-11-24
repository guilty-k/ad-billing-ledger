#!/usr/bin/env bash
# kind 클러스터를 만들고 전체를 배포한다. 여러 번 실행해도 된다.
#   deploy/k8s/up.sh           클러스터 생성 → 이미지 빌드·적재 → 배포 → 준비 대기
#   deploy/k8s/up.sh --no-build  이미지를 다시 빌드하지 않는다
set -euo pipefail
cd "$(dirname "$0")/../.."

CLUSTER=adledger
NAMESPACE=adledger
# 사용자의 ~/.kube/config(현재 컨텍스트 포함)를 건드리지 않도록 전용 kubeconfig를 쓴다.
export KUBECONFIG="${PWD}/deploy/k8s/.kubeconfig"
# metrics-server는 HPA가 CPU 사용률을 읽는 데 필요하다. 버전을 고정한다.
METRICS_SERVER=https://github.com/kubernetes-sigs/metrics-server/releases/download/v0.8.0/components.yaml
INFRA_IMAGES=(postgres:18-alpine redis:8-alpine apache/kafka:4.1.0)
APP_IMAGES=(ad-billing-ledger/biller:local ad-billing-ledger/collector:local)

k() { kubectl "$@"; }

if ! kind get clusters | grep -qx "${CLUSTER}"; then
  kind create cluster --config deploy/k8s/kind-cluster.yaml --wait 120s
else
  kind export kubeconfig --name "${CLUSTER}"
fi

if [[ "${1:-}" != "--no-build" ]]; then
  docker build --build-arg MODULE=biller -t ad-billing-ledger/biller:local .
  docker build --build-arg MODULE=collector -t ad-billing-ledger/collector:local .
fi

# 노드가 레지스트리에서 직접 받지 않도록 이미지를 미리 넣는다.
for image in "${INFRA_IMAGES[@]}"; do
  docker image inspect "${image}" > /dev/null 2>&1 || docker pull "${image}"
done
# `kind load docker-image`는 멀티 플랫폼 이미지에서 실패할 수 있어(로컬에 없는 플랫폼의 레이어를 찾는다),
# 지금 플랫폼만 tar로 저장해 넣는다.
platform="linux/$(docker version --format '{{.Server.Arch}}')"
archive_dir="$(mktemp -d)"
trap 'rm -rf -- "${archive_dir}"' EXIT
for image in "${INFRA_IMAGES[@]}" "${APP_IMAGES[@]}"; do
  archive="${archive_dir}/image.tar"
  docker save --platform "${platform}" --output "${archive}" "${image}"
  kind load image-archive --name "${CLUSTER}" "${archive}"
done

# metrics-server: kind의 kubelet 인증서는 자체 서명이라 검증을 끈다(로컬 전용 설정).
k apply -f "${METRICS_SERVER}"
k -n kube-system patch deployment metrics-server --type=json \
  -p '[{"op":"add","path":"/spec/template/spec/containers/0/args/-","value":"--kubelet-insecure-tls"}]' 2> /dev/null || true

# 비밀값은 저장소에 두지 않고 여기서 임의로 만든다. 이미 있으면 그대로 둔다.
k create namespace "${NAMESPACE}" --dry-run=client -o yaml | k apply -f -
if ! k -n "${NAMESPACE}" get secret adledger-secrets > /dev/null 2>&1; then
  k -n "${NAMESPACE}" create secret generic adledger-secrets \
    --from-literal=db-password="$(openssl rand -hex 16)" \
    --from-literal=click-token-secret="$(openssl rand -hex 32)"
fi

k apply -k deploy/k8s/base
# 같은 태그(:local)로 다시 빌드했을 수 있으므로 새 이미지로 교체한다.
if [[ "${1:-}" != "--no-build" ]]; then
  k -n "${NAMESPACE}" rollout restart deployment/biller deployment/collector
fi

for deployment in postgres redis kafka biller collector; do
  k -n "${NAMESPACE}" rollout status "deployment/${deployment}" --timeout=300s
done
k -n kube-system rollout status deployment/metrics-server --timeout=180s

k -n "${NAMESPACE}" get pods,hpa
echo "collector http://localhost:8080   biller http://localhost:8081"
echo "kubectl을 직접 쓰려면: export KUBECONFIG=${KUBECONFIG}"
