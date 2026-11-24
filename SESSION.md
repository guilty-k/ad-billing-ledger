# 세션 기록

세션: session_01DHBaNy2L8yPqNPQwjM7dib

다음에 이 작품을 이어서 할 세션이 이 파일만 읽고 이어갈 수 있게 유지한다.

- 용도: 공고 지원용 포트폴리오. 연결된 공고 폴더와 회사는 커밋하지 않는 `COMPANIES.local.md`(상위 폴더)에 있다.
- 마감: 2026-12-18(금) 제안 수락 기한. 목표는 12월 첫 주 데모 완성.

## 현재 상태

구상 → 작업 중. 범위 확정(2026-11-24), 뼈대 구성 시작.

## 결정 사항과 이유

- **문제**: 광고 클릭 과금. 클릭이 중복·지연·순서 뒤바뀜으로 들어와도 광고주에게 한 번만, 예산 안에서만 과금하고, 원장으로 정산을 증명한다.
- **구성**: `collector`(서빙·클릭 수집, DB 없음) → Kafka → `biller`(멱등 컨슈머, 과금 원장, 정산, 재집계). 계약은 `contracts`(Protobuf).
- **스택**: Kotlin + Spring Boot, Kafka, PostgreSQL, Redis, gRPC, Docker, Kubernetes(kind).
- **이벤트 형식은 Protobuf**: 필드 번호 기반이라 스키마 레지스트리 없이도 앞뒤 호환이 되고, 같은 IDL로 gRPC까지 쓴다. Avro는 writer 스키마가 필요해 레지스트리 없이는 구 컨슈머가 새 이벤트를 못 읽는다.
- **정본은 원장**: Redis 예산 카운터와 `budget_day.spent`는 파생값이다. 어긋나면 원장 기준으로 고친다.
- **예산 초과 클릭은 0원으로 원장에 남긴다**: 광고주는 예산을 넘겨 과금되지 않고, 초과 노출 비용은 플랫폼 지표로 본다.
- 범위 밖: RTB·경매, Go, ClickHouse·Flink, 타게팅.

## 다음 할 일

- [ ] contracts(proto) → biller → collector 순서로 구현
- [ ] 통합 테스트(Testcontainers), 동시성·중복 주입 테스트
- [ ] Docker 이미지, kind 매니페스트(Probe·HPA·graceful shutdown)
- [ ] 부하·장애 주입 데모와 측정 결과를 README에 정리
