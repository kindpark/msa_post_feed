# MSA 기반 SNS · 피드 시스템

X·Threads처럼 글을 올리고 팔로우한 사람의 글을 피드로 보는 SNS를 **서비스 4개로 나눠** 구현한 개인 프로젝트입니다.

기능을 많이 만드는 것보다, 서비스를 나눴을 때 생기는 문제를 **직접 만들어 보고 확인하는 것**을 목표로 했습니다.

- 서비스 사이에 오가는 이벤트가 유실되지 않는가
- 한 서비스에서 바꾼 인증 상태(로그아웃, 비밀번호 변경, 탈퇴)를 다른 서비스가 어떻게 아는가
- 브로커나 캐시가 죽었을 때 장애가 어디까지 번지는가

이 저장소(게시글·피드 서비스)가 프로젝트의 중심이며, 전체 구조와 다른 서비스 저장소는 아래에 정리했습니다.

---

## 목차

1. [전체 구조](#전체-구조)
2. [저장소](#저장소)
3. [핵심 설계](#핵심-설계)
4. [장애 실험](#장애-실험)
5. [기술 스택](#기술-스택)
6. [실행 방법](#실행-방법)
7. [테스트](#테스트)
8. [문서](#문서)
9. [남은 과제](#남은-과제)

---

## 전체 구조

```mermaid
flowchart LR
    B["브라우저<br/>(Vue)"] --> G["nginx 게이트웨이<br/>:80"]

    G -->|"/api/v1/posts, feeds, images"| P["post-feed<br/>글·피드·좋아요 :8082"]
    G -->|"/api/v1/notifications"| A["alarm<br/>알림 SSE :8084"]
    G -->|"/api/ 나머지"| U["user-service<br/>회원·인증·팔로우 :8081"]
    G -->|"/"| F["frontend<br/>정적 파일"]

    C["chat<br/>1:1 쪽지 :8083"]

    U --- UD[("user_db")]
    P --- PD[("post_db")]
    C --- CD[("chat_db")]
    A --- AD[("notification_db")]

    P -. "팔로우 목록 HTTP" .-> U
    C -. "팔로우 확인 HTTP" .-> U

    U -- "outbox 이벤트" --> MQ{{"RabbitMQ"}}
    P -- "outbox 이벤트" --> MQ
    C -- "이벤트" --> MQ
    MQ -- "notification.events" --> A
    MQ -. "회원 탈퇴" .-> P

    U --> R[("Redis")]
    P --> R
    A -. "토큰 버전 읽기" .-> R
    C -. "토큰 버전 읽기" .-> R

    A -- "SSE" --> B
```

- **밖에서 들어오는 문은 nginx 하나**입니다. 경로별로 서비스에 나눠 주고, 서비스끼리만 쓰는 `/internal` 주소는 밖에서 404로 막습니다.
- **DB는 서비스마다 따로** 둡니다(`user_db`, `post_db`, `chat_db`, `notification_db`). 다른 서비스의 테이블을 직접 읽지 않습니다.
- **동기 호출(HTTP)** 은 "지금 바로 답이 필요한 것"에만 씁니다. 피드를 만들 때 팔로우 목록, 쪽지를 보낼 때 팔로우 여부 확인.
- **비동기 이벤트(RabbitMQ)** 는 "조금 늦어도 되지만 잃어버리면 안 되는 것"에 씁니다. 좋아요·답글 알림, 회원 탈퇴 전파 등.
- **인증**은 user-service만 JWT를 발급(서명)하고, 나머지 서비스는 공개키로 검증만 합니다.

---

## 저장소

| 서비스 | 포트 | 하는 일 | 저장소 |
|---|---|---|---|
| **게시글/피드 (이 저장소)** | 8082 | 글, 답글, 좋아요, 재게시, 이미지, 피드 | [msa_post_feed](https://github.com/kindpark/msa_post_feed) |
| 회원/인증 | 8081 | 회원가입, 로그인, JWT 발급, 프로필, 팔로우, X 계정 연동 | [msa_login](https://github.com/kindpark/msa_login) |
| 채팅 | 8083 | 1:1 쪽지 (받는 사람이 보낸 사람을 팔로우해야 보낼 수 있음) | [msa-chat](https://github.com/kindpark/msa-chat) |
| 알림 | 8084 | 알림 저장, SSE 실시간 전송 | [alarm](https://github.com/kindpark/alarm) |
| 인프라 | 80 | docker compose, nginx 게이트웨이 설정 | [sns-infra](https://github.com/kindpark/sns-infra) |
| 프론트엔드 | - | 화면 (Vue 3. 설계와 백엔드 연동은 직접, 구현은 AI 도구 사용) | [sns-frontend](https://github.com/kindpark/sns-frontend) |

처음에는 하나의 Spring Boot 애플리케이션(모놀리스)으로 만들었고, 이후 서비스 단위로 분리했습니다. 그래서 각 저장소의 초기 커밋 기록이 일부 겹칩니다.

---

## 핵심 설계

### 1. 이벤트 유실 방지: Transactional Outbox + Publisher Confirms

게시글 저장과 메시지 발행을 따로 하면, DB 저장은 성공했는데 메시지는 못 보내는 경우가 생깁니다.

- 비즈니스 데이터와 **같은 트랜잭션 안에서** 발행할 이벤트를 `outbox` 테이블에 먼저 저장합니다.
- 별도의 발송 스케줄러가 `outbox`의 대기 중인 행을 읽어 RabbitMQ로 보냅니다.
- **Publisher Confirms + mandatory** 를 켜서, 브로커가 받았는지(ack)뿐 아니라 큐로 전달되지 못하고 되돌아온 메시지(returned)까지 확인합니다.
  - 큐가 없어서 버려지는 메시지에도 브로커는 ack를 줍니다. ack만 보면 유실을 못 막기 때문에 `getReturned()`까지 확인합니다.
- 실패하면 2초 간격으로 최대 10회 재시도하고, 그래도 안 되면 `failed`로 남깁니다. 원인을 고친 뒤 `pending`으로 되돌리면 다시 발송됩니다.
- 소비자는 **멱등**하게 만들어, 재발송으로 같은 이벤트가 두 번 와도 결과가 같습니다.
- 처리에 계속 실패하는 메시지는 무한히 재시도하지 않고 **DLQ**(예: `user.deleted.queue.dlq`)로 보냅니다.

### 2. 피드 캐시: Redis ZSET + 커서 페이지네이션

- 사용자별 피드를 Redis **ZSET** (`feed:{userId}`)에 글 id 목록으로 저장합니다.
- **점수(score)도 글 id**를 씁니다. 글 id는 자동 증가라 최신순과 같고, 시간값과 달리 같은 점수가 생기지 않습니다.
- 다음 페이지는 `ZREVRANGEBYSCORE feed:{id} (커서-1) -inf LIMIT 0 21` 로 **필요한 21개만** 가져옵니다. 한 페이지 20개에 다음 페이지가 있는지 확인용 1개를 더한 값입니다.
- 캐시는 사용자당 최대 200개(`feed.cache-size`)까지 보관합니다.
- 키를 두 개로 나눴습니다.
  - `feed:{userId}`: 글 id 목록
  - `feed:ready:{userId}`: 캐시가 유효한지 나타내는 플래그
  - 캐시를 무효화할 때는 **플래그만 지우고**, 목록의 TTL을 플래그보다 60초 길게 잡아 "플래그는 남았는데 목록만 사라진" 상태가 생기지 않게 했습니다.
- 팔로우 목록은 user-service에 HTTP로 물어봅니다(`FollowReader` → `HttpFollowReader`).

### 3. Redis가 죽어도 글쓰기와 피드는 동작

장애 실험에서 Redis를 끄자 피드뿐 아니라 글쓰기까지 실패했습니다. 원인을 찾아 두 가지를 고쳤습니다.

- **캐시 무효화를 커밋 이후로 이동**: 예전에는 쓰기 트랜잭션 안에서 캐시를 지웠기 때문에, Redis 예외가 나면 글 저장까지 롤백되고 기다리는 동안 DB 잠금과 커넥션도 쥐고 있었습니다. 지금은 `TransactionSynchronization.afterCommit()`으로 **커밋이 성공한 뒤에만** 무효화하고, 실패해도 로그만 남깁니다. 캐시는 TTL이 지나면 다시 만들어지므로 잠깐 옛 목록이 보이는 정도로 끝납니다.
- **피드 조회는 DB로 대체**: Redis 연결 실패나 타임아웃이 나면 DB에서 바로 피드를 만들어 보여 줍니다.
- Redis 타임아웃을 1초(`spring.data.redis.timeout=1000ms`)로 설정해, Redis가 응답하지 않을 때 요청이 오래 매달리지 않게 했습니다.

### 4. 서비스 간 인증과 무효화

- user-service만 **ES256(EC P-256) 개인키**로 JWT를 서명하고, 나머지 서비스는 **공개키로 검증만** 합니다. 다른 서비스가 털려도 토큰을 위조할 수 없습니다.
- 토큰은 HttpOnly, SameSite=Strict 쿠키로 주고받습니다. 게이트웨이를 거치면 프론트와 API가 같은 출처라 CORS가 필요 없습니다.
- **짧은 access 토큰 + refresh 토큰 로테이션**
  - refresh 토큰은 원문이 아니라 해시만 Redis에 저장합니다.
  - refresh 토큰을 쓰면 새 토큰으로 바꾸고 예전 것은 폐기합니다.
  - 교환 직후 30초 안에 같은 토큰이 다시 오면 여러 탭의 동시 요청으로 보고 같은 새 토큰을 돌려줍니다.
  - 그 시간이 지난 뒤 폐기된 토큰이 다시 오면 탈취로 보고, 그 사용자의 refresh 토큰을 전부 폐기합니다.
- **비밀번호 변경·탈퇴 시 이미 발급된 access 토큰도 무효화**
  - 사용자별 토큰 버전(`TV:{userId}`)을 Redis에 두고, 다른 서비스는 이를 읽기 전용으로 확인합니다.
  - Redis를 읽지 못하면 통과(fail-open)시켜, Redis 장애가 전체 로그인 장애로 번지지 않게 했습니다.
  - 설계 과정(4가지 방법 비교와 선택 이유): [JWT 무효화 정리](https://miniature-maple-90d.notion.site/12-42af13bfc3e88004a80dfee7f5b0dc37)
- **로그인 시도 제한**: 계정 기준과 IP 기준을 따로 세어, 한 IP에서 계정을 바꿔 가며 시도하는 경우도 막습니다.

### 5. 게이트웨이 (nginx)

- 경로별로 서비스에 나눠 줍니다. `/users/{id}/posts` 처럼 주소가 겹치는 경우도 규칙으로 구분합니다.
- 알림 SSE 경로는 버퍼링을 끄고 연결을 1시간까지 유지합니다.
- 서비스마다 다르게 해석될 수 있는 문자(`;`, 인코딩된 `; \ /`)가 들어간 주소는 게이트웨이에서 400으로 거절합니다. 예를 들어 `/api/v1/..;/..;/internal` 을 nginx는 `/api`로, Tomcat은 `/internal`로 볼 수 있기 때문입니다.
- 클라이언트가 보낸 `X-Forwarded-For` 는 믿지 않고 게이트웨이가 새로 씁니다. 로그인 시도 제한이 IP를 기준으로 하기 때문입니다.

### 6. 스키마 관리: Flyway

- 모든 서비스가 `ddl-auto=validate` 를 쓰고, 스키마는 `db/migration` 의 SQL만 기준으로 합니다.
- 마이그레이션 폴더가 빠진 채 빌드되면 조용히 넘어가지 않도록 `fail-on-missing-locations=true` 로 설정했습니다.

---

## 장애 실험

"망가뜨리기 전에 결과를 먼저 예측하고, 예측과 다른 곳의 이유를 적는다"는 규칙으로 로컬 Docker 환경에서 진행했습니다.

전체 기록: [장애 실험 기록 (Notion)](https://miniature-maple-90d.notion.site/427f13bfc3e881af9547e8091a11702f)

| 실험 | 예측 | 실제 결과 | 배운 점 / 조치 |
|---|---|---|---|
| RabbitMQ에서 큐 바인딩 삭제 후 좋아요 | 발행 확인이 있으니 실패로 남는다 | 예측대로 `Returned` → 10회 재시도 → 약 20초 뒤 `failed` | 큐가 없어도 브로커는 ack를 준다. `getReturned()` 확인이 필요하다 |
| RabbitMQ 컨테이너를 약 2분간 정지 | 20초 뒤 `failed`, 다시 켜도 안 나감 | **이벤트 유실 0건**, 복구 직후 3건 모두 자동 전송. 다만 그 2분 동안 **로그가 0줄** | 브로커가 응답하지 않으면 발송 스레드가 예외 없이 대기 상태로 멈춘다. `spring.rabbitmq.channel-rpc-timeout=5s` 로 5초 안에 실패로 처리 |
| Redis 피드 키 직접 조회 | 점수는 시간, 목록을 다 받아서 자른다 | 점수는 글 id, Redis에서 21개만 잘라 옴 | 키를 둘로 나눈 이유(유효 플래그)를 코드에서 다시 확인 |
| Redis 정지 | 피드만 실패한다 | **글쓰기·인용·삭제까지 실패** | 캐시 무효화를 커밋 이후로 옮기고, 피드 조회는 DB로 대체, Redis 타임아웃 1초 설정 ([핵심 설계 3](#3-redis가-죽어도-글쓰기와-피드는-동작)) |

> `connection-timeout` 은 효과가 없었습니다. 브로커를 일시정지(pause)해 연결은 살아 있고 응답만 없는 상황에서 매달렸고, `channel-rpc-timeout` 으로 해결했습니다. (Testcontainers로 다시 측정)

---

## 기술 스택

| 분류 | 사용 기술 |
|---|---|
| 언어 / 프레임워크 | Java 21, Spring Boot 4.1, Spring Security, Spring Data JPA |
| 데이터 | MySQL 8.4 (서비스별 DB), Redis 7, Flyway |
| 메시징 | RabbitMQ 3 (topic exchange, DLQ, Publisher Confirms, Transactional Outbox) |
| 인증 | JWT (jjwt 0.12, ES256), HttpOnly · SameSite=Strict 쿠키 |
| 인프라 | Docker, Docker Compose, nginx 1.27 |
| 테스트 | JUnit 5, Spring Boot Test, Testcontainers (MySQL, RabbitMQ) |
| CI | GitHub Actions |

---

## 실행 방법

### 1. 필요한 것

- Docker, Docker Compose
- 저장소들을 아래처럼 **같은 폴더 안에** 받아 둡니다. compose 파일이 상대 경로(`../post-feed` 등)로 각 서비스를 빌드합니다.

```
workspace/
├── sns-infra/      # docker-compose.yml, nginx/default.conf
├── demo/           # msa_login (user-service)
├── post-feed/      # msa_post_feed
├── alarm/alarm/    # alarm
└── sns-feed-msa/sns-feed-msa/frontend/   # 프론트엔드
```

### 2. 환경 변수

`sns-infra/.env` 파일을 만들고 아래 값을 채웁니다. 이 파일은 `.gitignore` 에 들어 있어 저장소에 올라가지 않습니다.

| 변수 | 설명 |
|---|---|
| `MYSQL_ROOT_PASSWORD` | MySQL 비밀번호 (DB 3개 공통) |
| `RABBITMQ_USERNAME`, `RABBITMQ_PASSWORD` | RabbitMQ 계정 |
| `JWT_PRIVATE_KEY` | JWT 서명용 EC(P-256) 개인키, Base64 (user-service만 사용) |
| `JWT_PUBLIC_KEY` | JWT 검증용 EC(P-256) 공개키, Base64 (모든 서비스) |
| `X_TOKEN_KEY` | X 연동 토큰 암호화용 AES-256 키, 32바이트 Base64 |
| `X_CLIENT_ID`, `X_CLIENT_SECRET` | X 개발자 앱 정보 |

### 3. 실행

```bash
cd sns-infra
docker compose up -d --build
```

- 화면과 API: `http://localhost`
- DB는 컨테이너가 처음 뜰 때 만들어지고, 테이블은 각 서비스가 시작할 때 Flyway가 만듭니다.
- 서비스는 헬스체크가 통과한 DB·Redis·RabbitMQ가 준비된 뒤에 시작합니다.
- 디버깅용 직접 접근 포트는 `127.0.0.1` 에만 열려 있습니다: user-service `8085`, post-feed `8086`, alarm `8087`

### 4. 서비스 하나만 로컬에서 실행할 때

인프라(MySQL, Redis, RabbitMQ)를 띄운 상태에서 각 저장소 폴더에서 실행합니다.

```bash
./gradlew bootRun
```

필요한 환경 변수: `DB_PASSWORD`, `RABBITMQ_PASSWORD`, `JWT_PUBLIC_KEY` (user-service는 `JWT_PRIVATE_KEY`, `X_TOKEN_KEY` 추가). 호스트를 바꾸려면 `DB_URL`, `REDIS_HOST`, `RABBITMQ_HOST`, `USER_SERVICE_URL` 을 지정합니다.

---

## 테스트

```bash
./gradlew test
```

- 통합 테스트는 **Testcontainers**로 MySQL과 RabbitMQ를 직접 띄워서 실행합니다. Docker가 켜져 있어야 합니다.
- push할 때마다 GitHub Actions에서 빌드와 테스트를 실행합니다.

---

## 문서

- [API 명세 (Notion, 최신)](https://miniature-maple-90d.notion.site/API-420f13bfc3e8814eb76dc7a60ed0bb94)
- [API 명세 (저장소 원본)](docs/API_SPEC.md)
- [장애 실험 기록](https://miniature-maple-90d.notion.site/427f13bfc3e881af9547e8091a11702f)
- [JWT 무효화 정리](https://miniature-maple-90d.notion.site/12-42af13bfc3e88004a80dfee7f5b0dc37)
- [프로젝트 전체 기록 (Notion)](https://miniature-maple-90d.notion.site/MSA-SNS-40ff13bfc3e8807c9257ecf3f0e38444)

---

## 남은 과제

- **채팅 서비스를 compose와 게이트웨이에 연결**: 지금은 chat 서비스를 따로 실행해야 하고, 게이트웨이 경로 규칙에도 아직 없습니다.
- **발송 장애 감지**: 브로커 장애 동안 로그가 남지 않았던 문제를 모니터링(대기 중인 outbox 개수 등)으로 보완하기

## 이 구조를 실무에서 그대로 쓸 것인가

이 규모의 서비스라면 실무에서는 **모놀리스로 시작하는 것이 맞다**고 판단합니다. 서비스를 나누면서 이벤트 유실, 인증 상태 동기화, 장애 전파처럼 모놀리스에서는 없던 문제가 생겼고, 배포·디버깅·데이터 정합성 비용이 얻는 이점보다 컸습니다. 이 프로젝트는 그 비용을 직접 겪어 보려고 일부러 MSA로 만들었습니다.
