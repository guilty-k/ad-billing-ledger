# 세션 기록

세션: local_2540ddee-f49f-40e3-a940-cf2877239a1d

다음에 이 작품을 이어서 할 세션이 이 파일만 읽고 이어갈 수 있게 유지한다.

- 용도: 공고 지원용 포트폴리오. 연결된 공고 폴더와 회사는 커밋하지 않는 `COMPANIES.local.md`(상위 폴더)에 있다.
- 마감: 2026-12-18(금) 제안 수락 기한. 목표는 12월 첫 주 데모 완성.

## 현재 상태

`v0.1` 완료(2026-11-25). 이슈 #1~#12와 PR #13~#23이 모두 main에 스쿼시 머지됐고 태그 `v0.1`을 찍었다. main의 CI 통과.
`v0.2`의 계약 진화 실습(#24, `ClickEvent.device_type`)은 PR #25로 2026-11-30 main에 머지됐다. 테스트는 80건(contracts 9, biller 40, collector 31).

열린 이슈·PR은 GitHub Project 보드에서 본다. 부하·장애 실험 결과는 `demo/README.md`.

## 작업 방식

- GitHub Project(`ad-billing-ledger`, 사용자 프로젝트 3번) + 이슈 → 브랜치 `타입/#번호-설명`(`gh issue develop`) → PR(`closes #번호`) 순서로 진행한다. `main` 직접 커밋은 하지 않는다.
- 이슈에는 문제·설계 결정·완료 조건을, PR에는 보장하는 것·검증(테스트 건수, 변이 검사)·이 PR에 없는 것을 적는다.
- **머지는 auto-merge 예약**(2026-11-26 사용자 결정): PR을 열면 `gh pr merge <N> --auto --merge`로 예약하고, CI `build`가 통과하면 GitHub가 merge commit으로 머지한다. 쌓은 PR(base가 다른 브랜치)은 앞 PR이 머지된 뒤 예약한다. 사용자가 보겠다고 한 PR은 예약하지 않는다.
- `main`에는 보호 룰셋(PR 필수, CI `build` 필수)이 걸려 있고, 머지된 브랜치는 자동 삭제된다.
- v0.1(PR #13~#23)은 스쿼시 머지였다. 쌓인 PR을 스쿼시로 차례로 머지하면 조상 관계가 끊겨 다음 브랜치가 충돌하므로 merge commit으로 바꿨다.
- 라벨: bug / feat / refactor / chore / docs / test. 보드 상태: Todo / In Progress / Done.

## 결정 사항과 이유

- **문제**: 광고 클릭 과금. 클릭이 중복·지연·순서 뒤바뀜으로 들어와도 광고주에게 한 번만, 예산 안에서만 과금하고, 원장으로 정산을 증명한다.
- **구성**: `collector`(서빙·클릭 수집, DB 없음) → Kafka → `biller`(멱등 컨슈머, 과금 원장, 정산, 재집계). 계약은 `contracts`(Protobuf).
- **스택**: Kotlin 2.4 + Spring Boot 4.2, Kafka, PostgreSQL 18, Redis, gRPC, Docker, Kubernetes(kind). JDK 21, Gradle 8.14.4.
- **이벤트 형식은 Protobuf**: 필드 번호 기반이라 스키마 레지스트리 없이도 앞뒤 호환이 되고, 같은 IDL로 gRPC까지 쓴다. Avro는 writer 스키마가 필요해 레지스트리 없이는 구 컨슈머가 새 이벤트를 못 읽는다.
- **정본은 원장**: Redis 예산 카운터와 `budget_day.spent_krw`는 파생값이다. 어긋나면 원장 기준으로 고친다.
- **예산 초과 클릭은 0원으로 원장에 남긴다**: 광고주는 예산을 넘겨 과금되지 않고, 초과 노출 비용은 플랫폼 지표로 본다.
- **테스트는 변이 검사로 확인한다**: 핵심 줄(잠금·정렬)을 빼면 테스트가 실패하는지 본 뒤 PR에 적는다.
- 설계 세부는 각 이슈 본문의 "설계 결정"에 있다.
- 범위 밖: RTB·경매, Go, ClickHouse·Flink, 타게팅, 관리 API 인증.

## 실행 환경 메모

- 로컬 Docker 자격 증명 헬퍼(`docker-credential-desktop`)가 응답하지 않을 때가 있다. 공개 이미지는 빈 `DOCKER_CONFIG` 폴더와 `DOCKER_HOST`(Docker Desktop 소켓)를 지정해 익명으로 받는다. Testcontainers 테스트도 같은 환경 변수로 돌린다.

## 다음 할 일

- [ ] (사용자 결정) 레포 공개 여부와 포트폴리오 첨부 방식, `LICENSE`
- [ ] 머지된 원격 브랜치 정리(기능 브랜치 11개가 남아 있다. 삭제는 사용자 확인 후)
- [ ] 다음 단계 후보는 `docs/design.md` 7절: 예산 슬라이스 선할당, 랙 기준 오토스케일, 무효 클릭 규칙(`device_type` 활용)
