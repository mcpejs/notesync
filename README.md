# notesync

[![CI](https://github.com/mcpejs/notesync/actions/workflows/ci.yml/badge.svg)](https://github.com/mcpejs/notesync/actions/workflows/ci.yml)

- **라이브 웹 데모:** https://notesync.3939390.xyz (원클릭 체험 로그인으로 격리된 임시 계정과 샘플 노트 3개를 바로 테스트할 수 있습니다)
- **Swagger UI (API 문서):** https://notesync.3939390.xyz/swagger-ui/index.html

Obsidian 같은 노트 앱을 직접 만들어 보려다 시작한 마크다운 노트 동기화 서버입니다. 두 기기가 같은 노트를 동시에 고칠 때 무엇을 남길지 정하는 일이 가장 어려웠습니다. 처음엔 `@Version`이면 충분하다고 봤지만, 테스트가 모두 통과한 뒤 동시 저장을 40번 돌려 보니 39번이 교착으로 실패했습니다. InnoDB 잠금 상태로 원인을 찾아 트랜잭션 첫 쿼리에서 문서 행을 잠그도록 고쳤고, 다음 날 터미널 두 개로 같은 교착을 손으로 재현했습니다. 이후 40만 문서 벤치마크 DB에서 `EXPLAIN ANALYZE`, N+1 쿼리 수, `k6` 부하 테스트와 HikariCP 풀 크기별 처리량을 직접 측정해 조회 성능과 커넥션 풀을 튜닝했습니다. 현재 웹 데모와 Swagger UI를 HTTPS로 공개 배포해 두었습니다.

**기술 스택:** Kotlin 2.3, Spring Boot 4.1, Spring Data JPA (Hibernate 7.4), MySQL 8.0, JWT (jjwt), Springdoc OpenAPI (Swagger UI), Spring Boot Actuator, JUnit 5, MockMvc, k6, Docker Compose, Nginx, Cloudflare Tunnel

```text
Web UI / CLI (폴더 하나 = 기기 하나)
  --HTTPS--> Cloudflare Tunnel --> Nginx (127.0.0.1:8088, /auth/ Rate Limit, 보안 헤더)
  --HTTP---> Spring Boot (127.0.0.1:8080, HikariCP 20) --> MySQL 8.0 (문서, 불변 버전, 문단 청크)
```

## 핵심 설계

### 1. 동시 수정은 409와 충돌 사본으로 처리

- **문제:** 두 기기가 같은 버전을 기준으로 고치고 저장하면, 서버가 나중 저장을 그냥 받아들일 때 먼저 저장한 내용이 조용히 사라집니다 (lost update).
- **결정:** 클라이언트가 저장할 때 자신이 본 버전(`baseVersionId`)을 보냅니다. 서버의 현재 버전과 다르면 서버가 그 내용을 새 문서 `제목(충돌 사본)`으로 저장하고 409 `VERSION_CONFLICT`와 사본 ID를 돌려줍니다.
- **근거:** 거절, 자동 병합, 나중 저장 우선과 비교했습니다. 자연어는 의미 단위로 나눌 수 없어서, 고친 곳이 겹치지 않아도 합친 결과가 모순될 수 있습니다. 사본은 요청 한 번 안에 두 내용을 모두 남기고, 어느 쪽을 쓸지는 사람이 나중에 정합니다. 버전은 불변으로 쌓고 문서는 현재 버전만 가리킵니다.

### 2. 동시 저장 교착: 문서 행을 먼저 잠금

- **문제:** 처음엔 JPA `@Version`으로 동시 저장을 막는다고 설계했습니다. 같은 기준 버전으로 진짜 동시 저장을 40번 돌리자 39번이 `CannotAcquireLockException`(500), 1번이 `DataIntegrityViolationException`이었고 `@Version` 예외는 0번이었습니다. 진 쪽은 사본을 받지 못했습니다.
- **원인:** `SHOW ENGINE INNODB STATUS`와 `performance_schema.data_locks`로 교착을 확인했습니다. 버전 INSERT의 FK 검사가 문서 행에 S 잠금을 잡고, 이후 문서 갱신의 X 잠금과 UNIQUE 키 대기가 엇갈렸습니다. 터미널 두 개로 같은 순서를 실행해 `ERROR 1213`을 손으로 재현했습니다.
- **결정:** 트랜잭션의 첫 쿼리에서 `SELECT ... FOR UPDATE`로 문서 행을 잠가 같은 문서의 저장을 줄 세웁니다. 첫 쿼리여야 하는 이유는 일반 SELECT가 먼저 스냅샷을 고정하면 기다린 뒤에도 낡은 값을 읽기 때문입니다.
- **결과:** 동시 저장 40번과 같은 키 동시 재시도 40번을 테스트로 넣었고, 모두 통과했으며 진 쪽은 전부 사본을 받습니다.

### 3. 같은 사용자의 청크 경합: 사용자 행을 먼저 잠금

- **문제:** 청크는 사용자별로 중복을 없앱니다 (`UNIQUE (user_id, content_hash)`). 같은 사용자의 서로 다른 문서 두 개가 같은 새 문단을 동시에 저장하면, 문서 잠금으로는 줄이 서지 않아 UNIQUE 충돌이 납니다.
- **결정:** 모든 저장 경로가 사용자 행, 문서 행 순서로 잠급니다. 순서를 한 함수 안에 넣어 빠뜨리거나 뒤집을 수 없게 했습니다.
- **근거:** 사용자 행 잠금 한 줄을 지우고 두 문서 동시 저장 테스트(40번)를 돌리면 `Duplicate entry`로 실패하고, 되돌리면 통과합니다. 다른 사용자의 저장은 막지 않는다는 점도 `UserLockIsolationTest`와 `k6` 다중 유저 쓰기 테스트로 확인했습니다. 잠금 시간을 제한하려고 버전당 청크를 4,096개로 제한했습니다.

### 4. 재시도용 멱등 키

- **문제:** 응답을 못 받은 클라이언트가 다시 보내면 버전이나 충돌 사본이 두 번 만들어질 수 있습니다.
- **결정:** 저장 요청마다 `Idempotency-Key`를 받아 `versions.client_request_id` UNIQUE로 같은 트랜잭션 안에서 기록합니다. 같은 키가 다시 오면 첫 결과를 돌려줍니다. CLI는 키를 `문서 ID + 기준 버전 + 내용 해시`로 계산해서, 재시도 때 키를 저장해 둘 필요가 없습니다.
- **근거:** 처음 생각한 메모리 캐시는 재시작, 동시 재시도, 커밋과 캐시 저장 사이의 장애에서 기록과 결과가 어긋납니다. 키에서 기준 버전을 빼면 내용을 되돌린 저장이 옛 저장의 재시도로 처리됩니다.

### 5. 내용은 문단 청크로 저장

- **결정:** 서버가 내용을 빈 줄 기준 문단으로 자르고 SHA-256으로 사용자별 중복을 제거해 DB `BLOB`에 저장합니다. 이어 붙이면 원본과 같습니다 (`\r\n` 포함).
- **근거:** 실제 노트 64개로 재 보니 청크 중앙값 183바이트, 최대 15,841바이트, 64KB를 넘는 문단은 0개였습니다. 청크가 작아서 파일 대신 DB에 두었고, 덕분에 버전과 같은 트랜잭션으로 롤백됩니다.
- **경계값:** `BLOB` 상한은 65,535바이트입니다. 65,536바이트는 `ERROR 1406`으로 거절되는 것을 확인했고, 더 긴 문단은 65,535바이트씩 자릅니다. 요청 본문은 1MB로 제한했습니다.
- **한계:** 클라이언트가 전체 내용을 보내므로 줄어드는 것은 저장 공간뿐이고 전송량은 줄지 않습니다.

### 6. 40만 문서 조회 성능과 N+1 개선

40만 문서(헤비 유저 1명 10만 건 포함)와 50만 버전을 적재한 전용 벤치 DB(`scripts/bench/seed_bench.py`)에서 `EXPLAIN ANALYZE`와 Hibernate Statistics로 전후 수치를 측정했습니다.

| 측정 항목 | Before | After | 개선 내용 |
|---|---|---|---|
| 최근 수정순 첫 페이지 (`LIMIT 20`) | 206 ms (정규화 조인 후 `Sort`) / 87.2 ms (단일 인덱스 `Sort`) | **0.47 ms** (`deleted_at` 추가 후 **0.66 ms**) | `documents.updated_at` 반정규화 + 복합 인덱스 `(user_id, deleted_at, updated_at DESC, id DESC)` |
| 깊은 페이지 (50,000번째 뒤 20건) | 157 ms (단일 인덱스 오프셋) / 99.7 ms (복합 인덱스 오프셋) | **0.50 ms** (`OR` 커서 조건) | `OFFSET` 순차 스캔 제거, `Index range scan`으로 20행만 조회 |
| 목록 최신 버전 번호 조회 N+1 (`N = 20`) | 21회 (39.82 ms) | **1회 (1.59 ms)** | `LEFT JOIN` DTO 프로젝션 (`DocumentQueryApiTest`) |
| 목록 최신 버전 번호 조회 N+1 (`N = 100`) | 101회 (73.69 ms) | **1회 (2.75 ms)** | 쿼리 수 101회 -> 1회, 응답 시간 26.8배 단축 |

MySQL 8.0의 `DESC` 복합 인덱스에서는 튜플 비교 `(updated_at, id) < (?, ?)`가 `Index range scan`으로 변환되지 않아 50,020행을 필터링하며 55.5 ms가 걸렸습니다. 이를 `updated_at < ? OR (updated_at = ? AND id < ?)`로 풀어 쓰자 0.50 ms로 111배 빨라졌고 Repository JPQL에도 같은 형태를 적용했습니다.

문서 삭제(`DELETE /documents/{id}`)는 FK 연쇄 삭제 락을 피하기 위해 `deleted_at` 소프트 삭제로 구현했습니다. 버전 저장과 충돌 사본 생성 시 `document.updatedAt == version.createdAt` 정합성이 깨지지 않는지도 자동화 테스트로 검증합니다.

### 7. `k6` 부하 테스트와 HikariCP 커넥션 풀 튜닝

40만 문서 벤치 DB 대상으로 `k6` 4종 시나리오(`scripts/bench/k6_*.js`)와 Spring Boot Actuator HikariCP 지표, MySQL `Innodb_row_lock_waits`를 함께 수집했습니다 (VU 50, 전 구간 5xx 에러율 0%).

| HikariCP Pool | Read (TPS / p95 / pending) | Mixed 80:20 (TPS / p95 / pending) | Multi-Write 50명 (TPS / p95 / acq avg) |
|---:|---|---|---|
| 10 (기본값) | 5,042 / 21.46 ms / 35 | 3,776 / 26.52 ms / 38 | 1,806 / 39.83 ms / 19.61 ms |
| **20 (채택)** | **5,737 (+13.8%) / 17.69 ms / 0** | 3,603 / 32.02 ms / 24 | **2,208 (+22.2%) / 32.51 ms / 6.30 ms** |
| 30 | 5,139 / 20.51 ms / 0 | 3,013 / 40.45 ms / 19 | 2,169 / 37.78 ms / 1.76 ms |
| 50 | 5,123 / 19.11 ms / 0 | 3,072 / 45.22 ms / 0 | 2,004 / 40.54 ms / 0.00 ms |

`pool = 10`에서는 혼합 부하 평균 응답(13.06 ms) 중 5.58 ms가 커넥션 대기였으나 `pool = 20`에서 Read +13.8%, 다중 유저 쓰기 +22.2%로 가장 좋은 결과가 나왔습니다. 반면 `30`, `50`에서는 커넥션 대기가 0인데도 DB 내부 경합과 컨텍스트 스위칭으로 오히려 TPS가 떨어지고 p95가 길어져 20을 채택했습니다.

단일 유저 동시 쓰기 경합(VU 10)은 261 TPS (`201` 1건, `409` 충돌 사본 3,931건, `5xx` 0건, `row_lock_waits +7,862`)였지만 서로 다른 50명의 동시 쓰기는 `row_lock_waits`가 거의 0인 상태로 2,208 TPS(8.5배)를 처리해 사용자 행 락 격리가 부하 상황에서도 동작함을 확인했습니다.

인덱스와 DTO 프로젝션, 커넥션 풀 튜닝만으로 40만 행 기준 읽기 5,737 TPS (p95 17.69 ms)가 나왔습니다. 개인 노트 목록은 사용자별로 나뉘고 저장 직후 최신 반영이 중요해 캐시 무효화 복잡도 대비 이득이 작다고 판단해 Redis 도입은 보류했습니다.

## 시연

웹 데모(https://notesync.3939390.xyz)에서는 회원가입 없이 **원클릭 체험 시작하기**로 검색, 마크다운 편집, 버전 히스토리 복원, 409 동시 수정 충돌 사본 비교를 바로 눌러 볼 수 있습니다.

CLI는 한 PC에서 폴더 `a`, `b`를 두 기기로 두고 동기화, 충돌 사본 생성, 사본 전달까지 검증했습니다.

```powershell
# 기기 A: 새 노트를 만들고 올림
cd notesync-demo\a
notepad 회의록.md          # "아무내용이나" 입력
notesync push

# 기기 B: 받음
cd ..\b
notesync pull
Get-Content 회의록.md -Encoding UTF8
```
```text
아무내용이나
```

```powershell
# B가 먼저 고쳐서 올림 -> A는 받기 전에 다르게 수정 후 pull/push
notesync pull
```
```text
건너뜀: 회의록.md 은 로컬과 서버가 모두 바뀌었습니다. push 하면 내 수정은 충돌 사본으로 보존됩니다
```
```powershell
notesync push
```
```text
충돌: 회의록.md 은 최신으로 바뀌었고, 내 수정은 회의록(충돌 사본).md 에 있습니다
```

## 실행 방법

Docker와 Compose v2가 필요합니다. `compose.yml`이 MySQL 8.0과 서버를 함께 띄웁니다 (`TZ=Asia/Seoul`, 기본 `HIKARI_MAX_POOL_SIZE=20`).

**1. 비밀 값 준비.** `.env.example`을 `.env`로 복사하고 값을 채웁니다. `.env`는 커밋하지 않습니다.

```bash
cp .env.example .env
chmod 600 .env
```

**2. 실행**

```bash
docker compose up -d --build
docker compose ps
docker compose logs app
```

- DB는 처음 뜰 때 `docs/schema.sql`로 테이블과 인덱스를 만들고 healthcheck가 통과한 뒤에 서버가 시작합니다.
- 서버는 `127.0.0.1:8080`에만 열립니다. 공개 배포 시에는 앞단에 Nginx 리버스 프록시(`deploy/nginx-notesync.conf`, `/auth/` 15r/m 속도 제한, 보안 헤더)와 Cloudflare Tunnel을 두어 서버 80, 443 포트를 열지 않고 HTTPS로 서비스합니다.
- Docker 없이 로컬 MySQL로 띄울 때는 `notesync_demo` DB에 `docs/schema.sql`을 넣고 `DB_PASSWORD`, `JWT_SECRET`을 환경 변수로 준 뒤 `./gradlew bootRun --args='--spring.profiles.active=demo'`를 실행합니다 (포트 18080).

**3. 테스트 실행**

```bash
./gradlew :test :cli:test
```

테스트 DB `notesync_test`를 사용하며 총 133개(서버 71개, CLI 62개)의 자동화 테스트가 실행됩니다.

**4. CLI 설치와 실행**

```bash
./gradlew :cli:installDist
export PATH="$PWD/cli/build/install/notesync/bin:$PATH"
export NOTESYNC_URL=https://notesync.3939390.xyz
# 로그인 또는 POST /auth/demo 응답의 accessToken을 NOTESYNC_TOKEN에 설정
mkdir -p ~/notesync-demo/a ~/notesync-demo/b
cd ~/notesync-demo/a && notesync push
```

## API

`/auth/**`, `/actuator/health`, `/swagger-ui/**`, `/v3/api-docs/**`를 뺀 모든 요청은 `Authorization: Bearer <토큰>`이 필요합니다. 남의 문서나 삭제된 문서는 없는 문서와 같은 404를 돌려줍니다. 상세 요청, 응답 스키마는 Swagger UI(https://notesync.3939390.xyz/swagger-ui/index.html)에서 바로 확인할 수 있습니다.

| 메서드 | 경로 | 성공 | 실패 / 비고 |
|---|---|---|---|
| POST | `/auth/signup` | 201 | 400 입력 오류, 409 이메일 중복 |
| POST | `/auth/login` | 200 | 400 입력 오류, 401 이메일 또는 비밀번호 불일치 |
| POST | `/auth/demo` | 200 | 격리된 임시 데모 계정과 샘플 노트 3개 생성 후 JWT 반환 |
| GET | `/users/me` | 200 | 401 |
| POST | `/documents` | 201 | 400 제목 100자 초과, 401 |
| GET | `/documents` | 200 | 400 잘못된 `cursor`/`size`, 401 (커서 페이징, `q` 제목 검색, 최신 버전 번호 포함) |
| GET | `/documents/{id}` | 200 | 401, 404 |
| PATCH | `/documents/{id}` | 200 | 400 빈 제목 또는 100자 초과, 401, 404 |
| DELETE | `/documents/{id}` | 204 | 401, 404 (소프트 삭제) |
| POST | `/documents/{id}/versions` | 201 | 400 키 없음 또는 형식 오류, 401, 404, 409 `VERSION_CONFLICT` (충돌 사본 생성), 411 길이 없음, 413 `BODY_TOO_LARGE` 또는 `TOO_MANY_CHUNKS` |
| GET | `/documents/{id}/versions` | 200 | 400 잘못된 `cursor`/`size`, 401, 404 (최신순 커서 페이징) |
| GET | `/documents/{id}/versions/{versionId}` | 200 | 401, 404 |
| GET | `/actuator/health` | 200 | 헬스체크 (운영 프로필에서 `health`만 노출) |

버전 저장은 `Idempotency-Key` 헤더(UUID)와 본문 `{"baseVersionId": <본 버전 또는 null>, "content": "..."}`를 받습니다. 409 본문에는 `currentVersionId`, `conflictCopyId`, `conflictCopyTitle`, `conflictCopyVersionId`(내 내용으로 만든 사본 버전, 같은 키로 다시 보내도 같은 값)가 들어 있습니다.

## 범위와 제한

- 서버와 웹 UI는 소프트 삭제(`DELETE /documents/{id}`)를 지원합니다. CLI는 서버에서 사라진 문서의 로컬 파일을 자동으로 삭제하지 않고 경고만 출력하며 유지합니다.
- CLI는 폴더 바로 아래의 UTF-8 `.md` 파일만 다룹니다. 하위 폴더와 이미지는 대상이 아닙니다.
- 처음 push하는 파일이 413(요청 1MB 초과 또는 문단 4,096개 초과)으로 거절되면 빈 문서가 남고 다른 기기에는 빈 파일로 나타납니다. 문서 생성과 버전 저장이 분리돼 있고 로컬 파일은 그대로여서 크기를 줄인 뒤 다시 push하면 같은 문서에 첫 버전으로 들어갑니다.

하지 않은 것:

- **자동 병합:** 충돌하면 두 내용을 모두 보존하고 사람이 고릅니다.
- **전송량 절감:** 클라이언트가 자르고 없는 청크만 올리는 API가 필요합니다.
- **Redis 캐시와 분산 잠금:** 단일 DB와 커넥션 풀 튜닝만으로 읽기 5,737 TPS가 나와 현 단계에서는 보류했습니다.

## 개발 방식

스키마, 충돌 처리, 잠금 순서, 청크 규칙 같은 핵심 설계와 인덱스, 커서 페이징, HikariCP 튜닝, Redis 미도입 판단은 직접 내리고 실측으로 검증했습니다. 처음 고른 `@Version` 방식은 동시 저장 실험에서 한 번도 동작하지 않았고 MySQL 8.0 `DESC` 복합 인덱스의 튜플 비교 함정도 `EXPLAIN ANALYZE`로 직접 확인해 해결했습니다. 반복 코드와 시연용 CLI, 웹 프론트엔드, 부하 테스트 스크립트는 AI의 도움을 받아 작성하고 검토했습니다.
