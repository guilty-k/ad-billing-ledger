COMPOSE := docker compose --env-file .env -f deploy/compose/docker-compose.yml

.PHONY: help test env up down logs smoke k8s-up k8s-down

help: ## 사용할 수 있는 명령
	@grep -E '^[a-z-]+:.*## ' $(MAKEFILE_LIST) | awk -F ':.*## ' '{printf "  make %-8s %s\n", $$1, $$2}'

test: ## 전체 빌드와 테스트 (Docker 필요: Testcontainers)
	./gradlew build

env:
	@./scripts/make-env.sh

up: env ## 로컬 전체 실행 (PostgreSQL, Redis, Kafka, biller, collector)
	$(COMPOSE) up --build --detach --wait
	@echo "biller    http://localhost:8081"
	@echo "collector http://localhost:8080"

down: ## 컨테이너와 데이터 볼륨을 내린다
	$(COMPOSE) down --volumes

logs: ## 앱 로그 따라가기
	$(COMPOSE) logs --follow biller collector

smoke: ## 서빙, 클릭, 원장 흐름 확인 (k6 필요)
	k6 run --no-usage-report --quiet demo/smoke.js

k8s-up: ## kind 클러스터에 전체 배포 (kind, kubectl 필요)
	./deploy/k8s/up.sh

k8s-down: ## kind 클러스터 삭제
	./deploy/k8s/down.sh
