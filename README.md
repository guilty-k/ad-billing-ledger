# ad-billing-ledger

광고 클릭이 중복되거나 늦게 도착하거나 서버가 도중에 죽어도, **한 번만, 예산 안에서만 과금**하고 그 사실을 원장으로 증명하는 클릭 과금 시스템.

Kotlin · Spring Boot 4 · Kafka · PostgreSQL · Redis · gRPC · Kubernetes

![운영 콘솔](docs/console.png)

## 무엇을 푸는가

클릭당 과금(CPC) 광고에서 돈이 틀어지는 지점은 정해져 있다.

- 같은 클릭이 여러 번 들어온다. 클라이언트가 재시도하고, 프로듀서가 재전송하고, 컨슈머가 죽었다 살아나 같은 메시지를 다시 읽는다.
- 여러 서버가 같은 캠페인 예산을 동시에 깎는다. 서빙은 밀리초 단위라 요청마다 DB 잠금을 잡을 수 없다.
- 정산을 마감한 뒤에 어제 클릭이 도착한다.
- 빠른 카운터(Redis)와 집계 테이블은 언젠가 원본과 어긋난다.

이 저장소는 위 상황을 실제로 만들어 놓고, 아래가 깨지지 않는 것을 테스트와 부하 실험으로 보인다.

## 보장하는 것과 증명

| 보장 | 방법 | 증명 |
|---|---|---|
| 클릭 1건은 원장에 한 행 | 멱등 키(`click:<event_id>`) 유니크 제약 + 캠페인·예산일 행 잠금 | 8개 스레드가 같은 클릭 400건을 3,200번 넣어도 400행 / 컨슈머 오프셋을 0으로 되돌려 전부 다시 읽어도 원장 불변 |
| 과금 합계 ≤ 일 예산 | 잠금 아래에서 한도 확인, 넘으면 0원 `UNBILLED` 행. DB `CHECK (spent <= limit)` | 부하 실험에서 예산 3만 원 캠페인이 30,000원에서 멈추고, 취소로 예산이 돌아온 뒤에도 30,000원을 넘지 않음 |
| 원장은 고쳐지지 않는다 | INSERT만. 취소는 음수 `REVERSAL` 행. UPDATE·DELETE·TRUNCATE는 트리거가 거부 | 동시 취소 요청 8개 중 1개만 성공 |
| 과금 이벤트를 버리지 않는다 | DB 커밋 → 오프셋 커밋 순서. 인프라 장애는 무한 재시도, 깨진 메시지만 DLT | 원장 표를 없앤 동안 랙 유지 → 복구 후 한 번씩 반영 |
| 반복 클릭은 첫 건만 과금한다 | 같은 캠페인·사용자의 직전 클릭과 60초 이내면 무효. 발생 시각만으로 판정하고 음수 `REVERSAL` 행으로 취소 | 늦게 도착한 클릭이 사이에 끼어도 같은 결과 / 진행 중인 과금 트랜잭션을 기다려 클릭을 놓치지 않음 / 과금과 스캔을 동시에 돌려도 한 번씩만 취소 |
| 취소된 금액은 서빙 예산으로 돌아간다 | 스냅숏에 실린 취소액을 collector가 소진 카운터에서 빼고 본다. 원장 소진액이 하한 | 예산이 찬 캠페인이 취소액만큼 다시 서빙 / Redis가 비워져도 원장 소진액 아래로 내려가지 않음 |
| 마감된 정산은 바뀌지 않는다 | 마감 뒤 도착분은 다음 정산의 조정 항목. 마감과 기록은 커서 행의 공유·배타 잠금으로 직렬화 | 과금 900건과 마감을 동시에 돌려도 합계 일치 |
| 파생값은 원장으로 복구된다 | 재집계가 원장 합계와 대조해 고친다. 마감 금액 불일치는 고치지 않고 알린다 | 잔액을 SQL로 변조 → 탐지·보정 |
| 스키마 변경이 배포된 서비스를 깨지 않는다 | Protobuf + 고정해 둔 기준선과의 호환성 테스트 | 필드 삭제·타입 변경·번호 변경을 넣으면 테스트 실패 / 실제로 필드를 추가해 구·신 형식이 섞인 토픽에서 과금 확인 |

테스트는 101건이고 통합 테스트는 실제 PostgreSQL·Kafka·Redis 컨테이너(Testcontainers)에 붙는다. 잠금·정렬·재시도 같은 핵심 줄은 **일부러 빼 보고 테스트가 실패하는지** 확인했다(변이 검사, 각 PR에 기록).

### 부하·장애 실험

kind 클러스터에서 초당 200 서빙을 90초 동안 넣으면서, 클릭의 25%를 같은 주소로 재전송하고, 부하 도중 biller 파드를 두 번 강제 종료하고 collector를 롤링 재시작했다.

| 항목 | 결과 |
|---|---|
| HTTP 실패 | 0건 / 24,682건 |
| 수락된 클릭 | 5,430건 (재전송 1,258건 별도) |
| 원장에 기록된 클릭 | 5,430건 |
| 유실 / 중복 과금 / 한도 초과 과금 | 0 / 0 / 0 |
| 무효 클릭 취소 | 797건, 69,790원 (다시 스캔하면 0건) |
| 원장 불변식 6종 | 위반 0건 |

노트북 한 대에서 부하 생성기까지 같이 돌린 숫자다. 처리량 한계가 아니라 정합성을 본 실험이다. 조건·캠페인별 수치·재현 방법은 [demo/README.md](demo/README.md)에 있다.

## 구성

```mermaid
flowchart LR
    client([클라이언트])
    subgraph collector["collector (DB 없음, 수평 확장)"]
        serve["GET /v1/ads<br/>메모리 스냅숏으로 선택"]
        click["GET /v1/clicks<br/>서명 토큰 검증"]
    end
    redis[("Redis<br/>소진 카운터 · Frequency Cap")]
    kafka{{"Kafka<br/>ad.click.v1 · ad.impression.v1"}}
    subgraph biller["biller"]
        consumer["멱등 컨슈머"]
        ledger["과금 원장 · 정산 · 재집계"]
        directory["gRPC CampaignDirectory"]
    end
    pg[("PostgreSQL<br/>ledger_entry (INSERT만)")]
    dlt{{"ad.click.v1.dlt"}}

    client --> serve
    client --> click
    serve -. "Lua 원자 연산" .-> redis
    click -. "소진 예약" .-> redis
    click -- "ack 뒤 302" --> kafka
    serve -- "노출(유실 허용)" --> kafka
    kafka --> consumer --> ledger --> pg
    consumer -- "깨진 메시지" --> dlt
    directory -- "1초마다 스냅숏 + 원장 과금액" --> serve
    ledger --- directory
```

| 모듈 | 역할 |
|---|---|
| `contracts` | Protobuf 계약(클릭·노출 이벤트, 캠페인 스냅숏 gRPC, 클릭 토큰)과 호환성 테스트 |
| `collector` | 서빙(예산 게이트·Pacing·Frequency Cap)과 클릭 수집. 요청 경로에 DB가 없다 |
| `biller` | Kafka 멱등 컨슈머, 과금 원장, 정산 마감, 재집계, 캠페인 관리 API, 운영 콘솔 |

핵심 생각은 **빠른 길과 정확한 길을 나누는 것**이다. 서빙은 메모리와 Redis의 근삿값으로 빠르게 판단하고, 정확한 한도는 원장이 지킨다. 그 사이에 생기는 소폭의 초과 노출은 0원 행으로 원장에 남아 숫자로 보인다(부하 실험에서 300건 대비 4건).

## 실행

필요한 것: Docker, JDK 21, (데모) [k6](https://k6.io), (Kubernetes) kind·kubectl.

```bash
make test       # 전체 빌드와 테스트
make up         # compose로 전체 실행: collector :8080, biller·콘솔 :8081
make smoke      # 서빙 → 클릭 → 원장 흐름 확인
make down

make k8s-up     # kind 클러스터에 배포(Probe, HPA, PDB)
demo/chaos.sh   # 부하 + 장애 주입 + 원장 검증 + 재집계
make k8s-down
```

콘솔은 http://localhost:8081 에서 본다.

<details>
<summary>API 한눈에 보기</summary>

| 서비스 | 요청 | 설명 |
|---|---|---|
| collector | `GET /v1/ads?placementId=&userId=` | 광고 하나. 없으면 204 + `X-No-Fill` |
| collector | `GET /v1/clicks?t=<토큰>` | 클릭 기록 후 302. 브로커에 싣지 못하면 503 + `Retry-After` |
| biller | `POST /v1/advertisers`, `POST /v1/campaigns` | 광고주·캠페인 생성 |
| biller | `GET /v1/campaigns`, `PATCH /v1/campaigns/{id}` | 오늘 집계와 함께 조회, 예산·상태 변경 |
| biller | `GET /v1/ledger`, `POST /v1/reversals` | 원장 조회, 과금 취소(멱등) |
| biller | `POST /v1/invalid-clicks/scans`, `GET /v1/invalid-clicks/scans` | 무효 클릭 판정·일괄 취소 실행, 이력 |
| biller | `POST /v1/settlements/close`, `GET /v1/settlements` | 정산 마감, 조회 |
| biller | `POST /v1/reconciliations`, `GET /v1/reconciliations` | 재집계 실행, 이력 |
| biller | `GET /v1/invariants` | 원장 불변식 6종 검사 |
| biller | gRPC `CampaignDirectory/ListActiveCampaigns` | collector용 캠페인 스냅숏 |

</details>

## 의존성이 죽었을 때

| 상황 | 서빙 | 클릭 | 과금 |
|---|---|---|---|
| biller 불통 | 마지막 스냅숏으로 60초, 이후 204 | 계속 받음 | Kafka에 쌓였다가 복구 후 처리 |
| Redis 불통 | 204 (소진액을 모르는 채로 내보내지 않음) | 계속 받음 | 영향 없음 |
| Kafka 불통 | 계속 | 503 + `Retry-After`, 예약 되돌림 | 대기 |
| PostgreSQL 불통 | 스냅숏 만료 전까지 계속 | 계속 받음 | 같은 배치를 무한 재시도(건너뛰지 않음) |
| 컨슈머가 처리 도중 종료 | – | – | 재전달되고 멱등 키가 걸러 냄 |

## 설계 문서

결정과 버린 대안은 [docs/design.md](docs/design.md)에 모았다. 각 결정의 배경과 검증은 이슈와 PR에 있다.

| 주제 | 이슈 |
|---|---|
| 이벤트·RPC 계약과 호환성 관문, 계약 변경 실습 | #1, #24, #30 |
| 과금 원장: 멱등 기록, 예산 한도, 취소 | #2 |
| 정산 마감과 재집계 | #3 |
| 무효 클릭 탐지와 일괄 취소, 취소액을 서빙 예산에 돌려주기, 판정 재료 보존 기간 | #28, #30, #34 |
| Kafka 멱등 컨슈머와 DLT | #4 |
| 캠페인 API와 gRPC 스냅숏 | #5 |
| 서빙, 예산 게이트, Pacing, Frequency Cap, 클릭 수집 | #6 |
| compose, 이미지, Kubernetes 배포 | #7, #8 |
| 부하·장애 주입 데모 | #9 |

## 하지 않은 것

숨기지 않고 적는다.

- **경매·타게팅·입찰 최적화**: 서빙은 단가가 높은 순서로 고른다.
- **처리량 한계 측정**: 노트북 한 대에서 정합성만 확인했다.
- **인스턴스별 예산 슬라이스 선할당**: 지금은 모든 collector가 Redis 카운터 하나를 본다. 인스턴스가 많아지면 Redis 왕복을 줄이려고 예산을 조각으로 나눠 줄 자리다.
- **인프라 고가용성**: Kafka·PostgreSQL·Redis는 단일 복제본이다. 스키마 레지스트리도 두지 않았다.
- **관리 API·콘솔 인증**: 내부망과 게이트웨이를 전제한다.
- **무효 클릭 탐지의 폭**: 규칙은 "짧은 간격의 반복 클릭" 하나다. IP·기기 지문, 봇 트래픽, 클릭 농장 같은 탐지는 없다.
- **OLAP 리포팅**: 노출 수는 근사 집계다.

## 출처와 사용한 도구

| 항목 | 종류 | 출처 | 라이선스·약관 |
|------|------|------|---------------|
| Claude Code | AI 도구 | https://claude.com/claude-code | Anthropic 상용 약관. 설계 검토와 코드·테스트·문서 작성에 사용 |
| Spring Boot, Spring for Apache Kafka, Spring gRPC | 코드(의존성) | https://spring.io | Apache-2.0 |
| Kotlin | 코드(의존성) | https://kotlinlang.org | Apache-2.0 |
| Protocol Buffers | 코드(의존성) | https://protobuf.dev | BSD-3-Clause |
| gRPC Java | 코드(의존성) | https://grpc.io | Apache-2.0 |
| Flyway (Community) | 코드(의존성) | https://flywaydb.org | Apache-2.0 |
| Testcontainers | 코드(테스트 의존성) | https://testcontainers.com | MIT |
| Apache Kafka | 실행 환경(컨테이너 이미지) | https://kafka.apache.org | Apache-2.0 |
| PostgreSQL | 실행 환경(컨테이너 이미지) | https://www.postgresql.org | PostgreSQL License |
| Redis 8 | 실행 환경(컨테이너 이미지) | https://redis.io | RSALv2 / SSPLv1 / AGPLv3 중 선택. 수정 없이 실행만 한다 |
| Eclipse Temurin | 실행 환경(JDK·JRE 이미지) | https://adoptium.net | GPLv2 + Classpath Exception |
| kind, metrics-server | 실행 환경(로컬 Kubernetes) | https://kind.sigs.k8s.io | Apache-2.0 |
| k6 | 도구(부하 생성) | https://k6.io | AGPL-3.0. 스크립트만 작성하고 도구는 수정·배포하지 않는다 |

그 밖의 전이 의존성은 각 프로젝트의 라이선스를 따른다. 외부 데이터·이미지·코드 조각은 가져오지 않았다. 화면의 캠페인과 숫자는 데모 스크립트가 만든 값이다.

## 라이선스

`LICENSE` 파일을 두지 않는다. 코드는 읽을 수 있지만 사용·수정·재배포 권한은 부여하지 않는다.
