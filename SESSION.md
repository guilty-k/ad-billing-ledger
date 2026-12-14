# 세션 기록

루트 세션: local_8643c650-14dd-48f5-9bfc-382a89ecd07f
작업 세션: local_2540ddee-f49f-40e3-a940-cf2877239a1d

루트 세션이 이 파일을 읽고 다음 작업을 작업 세션에 넘긴다. 이 파일만 읽고 이어갈 수 있게 유지한다.

- 용도: 공고 지원용 포트폴리오. 연결된 공고 폴더와 회사는 커밋하지 않는 `COMPANIES.local.md`(상위 폴더)에 있다.
- 마감: 2026-12-18(금) 제안 수락 기한.

## 현재 상태

`v0.1` 완료(2026-11-25). 이슈 #1~#12와 PR #13~#23이 모두 main에 스쿼시 머지됐고 태그 `v0.1`을 찍었다. main의 CI 통과.
`v0.2` 범위 완료(2026-12-08, 마일스톤 `v0.2`). 남은 후보는 하지 않거나 보류하기로 했고 이유는 `docs/design.md` 7절에 있다(#38).
- 계약 진화 실습(#24, `ClickEvent.device_type`): PR #25로 2026-11-30 머지.
- 무효 클릭 탐지와 일괄 취소(#28): 같은 캠페인·사용자의 직전 클릭과 60초 이내인 클릭을 매분 배치가 `REVERSAL`로 취소한다. 판정 재료는 `click_trace`, 실행 이력은 `invalid_click_run`. 설계는 `docs/design.md` 3절.

- 취소액을 서빙 예산에 돌려주기(#30): biller가 스냅숏에 그날 취소액(`ledger_reversed_krw`, 파생값 `budget_day.reversed_krw`)을 싣고 collector가 `max(Redis 카운터 − 취소액, 원장 소진액)`으로 본다. 계약 기준선 `0003`. 불변식은 6종이 됐다.

- 부하·장애 실험 재측정(#32, 2026-12-07): 무효 클릭 취소와 취소액 환원이 켜진 상태로 kind에서 다시 쟀다. 유실·중복 과금·한도 초과 0, 무효 클릭 797건 취소, 불변식 6종 위반 0. 결과는 `demo/README.md`.

- 판정 재료 보존 기간(#34): `click_trace`는 발생 7일 뒤 매일 03:20에 지운다. 스캔 전인 행은 남긴다.

- 운영 콘솔에 무효 클릭 표시(#36): 캠페인 표의 "오늘 취소" 열, 무효 클릭 탐지 섹션(최근 스캔 5건, "지금 스캔" 버튼). 새 API 없이 기존 API만 쓴다. 재집계 표가 `BUDGET_REVERSED` 드리프트를 광고주 정산으로 잘못 적던 것도 고쳤다.

테스트는 101건(contracts 13, biller 54, collector 34).

열린 이슈·PR은 GitHub Project 보드에서 본다. 부하·장애 실험 결과는 `demo/README.md`.

## 작업 방식

- GitHub Project(`ad-billing-ledger`, 사용자 프로젝트 3번) + 이슈 → 브랜치 `타입/#번호-설명`(`gh issue develop`) → PR(`closes #번호`) 순서로 진행한다. `main` 직접 커밋은 하지 않는다.
- 이슈에는 문제·설계 결정·완료 조건을, PR에는 보장하는 것·검증(테스트 건수, 변이 검사)·이 PR에 없는 것을 적는다.
- **머지는 스쿼시 전용 auto-merge 예약**(2026-11-26 auto-merge, 2026-11-30 스쿼시 전용 사용자 결정): PR을 열면 `gh pr merge <N> --auto --squash`로 예약하고, CI `build`가 통과하면 GitHub가 머지한다. PR 제목이 `main`의 커밋 제목, PR 본문이 커밋 본문이 된다. 사용자가 보겠다고 한 PR은 예약하지 않는다.
- 쌓은 PR(base가 다른 브랜치)은 앞 PR이 머지된 뒤 `git rebase --onto origin/main <앞 브랜치의 마지막 커밋> <내 브랜치>`로 내 커밋만 옮기고 `git push --force-with-lease`한 다음 예약한다.
- `main`에는 보호 룰셋(PR 필수, CI `build` 필수)이 걸려 있고, 레포는 스쿼시 머지만 허용하며 머지된 브랜치는 자동 삭제된다.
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
- **공개와 라이선스**(2026-12-14 사용자 결정): 레포와 프로젝트 보드를 공개로 전환했다. `LICENSE`는 두지 않는다(읽기만 가능, 사용·수정·재배포 권한은 주지 않음). 공개 전 점검에서 비밀값·절대 경로·회사명이 파일·이력·이슈·PR에 없음을 확인했다.

## 실행 환경 메모

- 로컬 Docker 자격 증명 헬퍼(`docker-credential-desktop`)가 응답하지 않을 때가 있다. 공개 이미지는 빈 `DOCKER_CONFIG` 폴더와 `DOCKER_HOST`(Docker Desktop 소켓)를 지정해 익명으로 받는다. Testcontainers 테스트도 같은 환경 변수로 돌린다.

- PR #29는 CI가 통과하고도 auto-merge가 몇 분 동안 실행되지 않았다. `gh pr merge N --disable-auto` 뒤 다시 `--auto --squash`를 걸자 바로 머지됐다.

- GitHub Project 항목이 30개를 넘었다. `gh project item-list 3 --owner guilty-k`에 `--limit 200`을 주지 않으면 새 이슈가 조회되지 않는다.
- kind 데모는 `DOCKER_CONFIG`(빈 설정 + `cli-plugins` 링크)와 `DOCKER_HOST`를 준 채 `deploy/k8s/up.sh` → `demo/chaos.sh` → `deploy/k8s/down.sh` 순서로 돌렸다. 전체 10분쯤 걸린다.

## 다음 할 일

- [ ] (사용자 결정) 포트폴리오 첨부 방식
- [ ] 다시 볼 조건이 생기면: `UNBILLED` 비율이 커지면 예산 슬라이스 선할당, 지표 어댑터를 들일 수 있으면 랙 기준 biller 오토스케일, 기기별 클릭 데이터가 쌓이면 `device_type` 규칙(`docs/design.md` 7절)
