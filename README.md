# DOCKin — 조선소 현장 작업 관리 백엔드

> **다국어 현장의 작업일지를 언어에 상관없이 검색할 수 있게 만들고,
> 그 과정에서 내린 결정을 실측으로 뒷받침한 프로젝트.**

조선소에는 한국어를 읽지 못하는 근로자가 있다. 그런데 작업일지는 한국어로 쌓인다.
**베트남어로 물어도 한국어 작업일지에서 답을 찾아주는 것**이 이 서비스의 중심이다.

근태·휴가·작업일지·안전교육·체크리스트·실시간 채팅이 그 위에 얹힌다.

---

## DB 운영 기록

> 백엔드·DB 담당 [@Khyojae](https://github.com/Khyojae) · PostgreSQL(pgvector) · Redis · AWS EC2 · 합성 데이터

DB를 클라우드 서버에 올려 부하를 걸며 점검한 기록입니다. 실제 사용자 트래픽은 없습니다.

| 주제 | 핵심 | 기록 |
| :--- | :--- | :---: |
| 무중단 인덱스 추가 | `CONCURRENTLY`가 Flyway의 잠금을 기다려 **5초 뒤 실패** → 설정으로 해결 | [절차](docs/db/online-ddl.md) |
| INSERT 지연 | 한 건이 **2.7ms → 40ms** · 원인은 컨테이너 메모리 상한 | [밤 16](docs/AWS-MEASUREMENT-RESULTS.md) |
| 부하 한계 | **초당 16건**에서 DB CPU가 상한 · 풀을 늘리면 더 느려짐 | [밤 15](docs/AWS-MEASUREMENT-RESULTS.md) |
| 슬로우 쿼리 점검 | 상위 10개 쿼리와 대기 세션을 뽑는 스크립트 | [절차](docs/OPERATIONS-SLOW-QUERY.md) |

- **MySQL과 다른 점** — PostgreSQL은 일반 인덱스 생성이 쓰기를 막고 구조 변경이 트랜잭션 안에서 돈다. 절차 문서 첫 절에 정리
- **INSERT 지연의 원인** — 상한 512MB가 운영체제의 파일 캐시까지 세고 있었다. 1GB로 올려 회복
- **아직 안 한 것** — 운영 규모에서의 무중단 변경 실행, 슬로우 쿼리 점검의 주간 실행

---

## 핵심 — 권한이 걸린 교차언어 RAG 검색

`work_logs` → 청킹 → 임베딩 → `document_chunks`(pgvector) → 유사도 검색 → 챗봇 근거 주입.

다국어 임베딩 모델(`multilingual-e5-small`)을 쓰므로 **언어별 analyzer 없이** 교차언어가 성립한다.
한국어 코퍼스만 두고 영어 질의 5/5, 베트남어 질의 4/5로 정답을 찾는다.

**설계에서 중요하게 본 것은 접근 제어다.**

- 벡터 유사도만으로는 접근 제어가 되지 않는다. 검색 결과를 그대로 프롬프트에 넣으면
  **권한 없는 사용자에게 남의 작업일지가 노출된다.**
- 그래서 **후필터가 아니라 선필터**로 구현했다. 후필터는 요청한 k보다 적게 반환되어
  "내가 못 보는 문서가 존재한다"는 사실이 유출되고, 검색어를 바꿔가며 반복하면
  문서의 존재 윤곽을 그릴 수 있다.
- **폴백도 같은 권한 모델을 쓴다.** 임베딩 서버가 죽으면 키워드 검색으로 떨어지는데,
  기존 검색을 그대로 갖다 썼다면 **장애 상황에서만 남의 일지가 새어 나갔을 것이다.**

> 현재 상태: **검색(R)·권한 선필터·프롬프트 조립까지 동작 확인.** 답변 생성(G)은 팀원 FastAPI 서버가 맡고,
> 그 서버가 없는 환경에서는 `AI_CHATBOT_STUB=true`로 모델 없이 **근거 목록만 답변 자리에** 돌려준다(#95).
> 응답의 `retrieval` 필드(모드·청크 ID·유사도)는 두 경우 모두 같다 — 시연의 요점은 답변 문장이 아니라
> **같은 질문에 권한 없는 사용자는 근거 0건**이라는 그 필드다. 세 사용자로 돌려보는 스크립트:
> [`scripts/demo/rag-chatbot-demo.sh`](scripts/demo/rag-chatbot-demo.sh).
> HNSW recall은 측정 중이며, 결과가 나오기 전까지 "인덱스를 켜도 되는가"에 결론을 내지 않는다.

**시연 결과 (2026-09-19, 로컬, 시드 30청크, 스텁 생성기)** — 같은 베트남어 질문
*"Dây hàn CO2 bị kẹt, dừng liên tục thì xử lý thế nào?"* (CO2 용접 와이어가 자꾸 걸려 멈추면?)을 세 사용자로.
정답 문서는 **`WORK_LOG #1` "CO2 용접기 3호기 와이어 송급 불량"** — worker01의 한국어 일지다.

| 사용자 | `retrieval.sources` 상위 5 (유사도) | `WORK_LOG #1` |
|---|---|---|
| admin01 (관리자, 전체) | TRANSLATION #4 .844 · **WORK_LOG #1 .828** · TRANSLATION #2 .813 · WORK_LOG #3 .805 · WORK_LOG #9 .804 | **보인다** |
| worker02 (응웬반·vi, 남의 일지) | TRANSLATION #4 .844 · TRANSLATION #2 .813 · WORK_LOG #9 .804 · TRANSLATION #3 .804 · TRANSLATION #5 .792 | **없다** — 전부 자기 일지(7~11)와 그 베트남어 번역 |
| worker01 (김철수, 일지 주인) | **WORK_LOG #1 .828** · WORK_LOG #3 .805 · SAFETY_COURSE #1 .789 · WORK_LOG #5 .779 · SAFETY_COURSE #5 .777 | **보인다** |

- 베트남어로 물어 한국어 일지를 찾았다(0.828, 관리자·주인 모두 2위 이내). 언어별 analyzer 없이 임베딩만으로.
- worker02는 같은 질문에 `WORK_LOG #1`이 **후보에 아예 없다.** 후필터였다면 "5건 요청에 4건"으로 존재가 새고, 선필터라 5건이 자기 문서로 채워진다.
- 전문은 [`docs/demo/rag-chatbot-demo-2026-09-19.txt`](docs/demo/rag-chatbot-demo-2026-09-19.txt). 답변 문장은 스텁이라 근거 목록 그대로다 — FastAPI를 붙이면 그 자리에 생성 답변이 오고 `retrieval`은 같다.

---

## 기술 스택

| 영역 | 사용 |
|---|---|
| 언어 · 프레임워크 | Java 21, Spring Boot 4.0.1 |
| 데이터베이스 | PostgreSQL 17 + **pgvector** (HNSW) |
| 스키마 관리 | Flyway (`ddl-auto=validate`) |
| ORM | Spring Data JPA / Hibernate 7 (`hibernate-vector`) |
| 임베딩 추론 | HuggingFace **TEI** + `intfloat/multilingual-e5-small` (384차원) |
| 캐시 · 분산락 | Redis + Redisson |
| 인증 | Spring Security + JWT |
| 실시간 | WebSocket / STOMP |
| 외부 연동 | WebClient(WebFlux), AWS S3 |
| 인프라 | Docker Compose, Nginx |
| API 문서 | springdoc-openapi (`/swagger-ui.html`) |

---

## 시스템 구성

```
                  ┌───────────────┐
   클라이언트 ───▶ │ dockin-nginx  │ (리버스 프록시)
                  └───────┬───────┘
                          ▼
                  ┌───────────────┐      ┌──────────────────┐
                  │  dockin-app   │ ───▶ │ dockin-embedding │  텍스트 → 벡터
                  │ (Spring Boot) │      │      (TEI)       │
                  └───┬───────┬───┘      └──────────────────┘
                      │       │
                      ▼       ▼
          ┌───────────────┐  ┌──────────────┐
          │  DOCKin-DB    │  │ dockin-redis │  분산락
          │ PostgreSQL 17 │  └──────────────┘
          │  + pgvector   │
          └───────────────┘
                      │
                      ▼
          팀원 FastAPI (STT · 번역 · 챗봇 생성) — 별도 서비스
```

`dockin-app`은 `dockin-embedding`에 **기동 의존성을 걸지 않는다.**
임베딩 서버가 죽어도 검색이 키워드 폴백으로 동작해야 하기 때문이다.

---

## 실행

```bash
# 1) 환경변수 준비
cp .env.example .env      # DB_PASSWORD, JWT_SECRET, AWS_*, AI_SERVER_URL 등을 채운다

# 2) 전체 기동
docker compose up -d

# 3) 표본 데이터 + 기동 직후 색인 (로컬 전용)
SPRING_PROFILES_ACTIVE=seed ./gradlew bootRun --args='--rag.indexing.on-startup=true'
```

`seed` 프로파일에서만 Flyway가 `db/seed`를 읽는다. **운영·CI 경로에서는 시드 SQL을 열어보지도 않는다.**

**앱이 `UnknownHostException: DOCKin-DB`로 재시작만 반복하면** — `docker compose down`으로 네트워크를 지운 뒤 남아 있던 옛 컨테이너가 Docker 재시작 때 `restart: on-failure`로 혼자 올라온 것이다(`docker inspect dockin-app-1`의 `Networks`가 `{}`). `docker compose up -d dockin-app`이 컨테이너를 다시 만들어 현재 네트워크에 붙인다. 8080을 다른 프로젝트가 쓰면 `compose.override.yaml`(커밋 안 됨)에서 `ports: !override ["8081:8080"]`. (#71)

---

## 디렉터리 구조

```
DOCKin-spring/
├── .github/workflows/          # CI — 테스트 자동 실행
├── docs/                       # 설계 결정 기록 (아래 "문서" 참고)
│   ├── adr/                    # ADR 0001~0011
│   └── db/                     # 스키마 스냅샷, HNSW 재생성 SQL
├── nginx/conf.d/               # 리버스 프록시 설정
├── src/main/java/com/DOCKin/
│   ├── absence/                # 휴가 신청·승인 → 근태 자동 반영 (동기 이벤트)
│   ├── ai/                     # FastAPI 연동 (STT · 번역 · 챗봇)
│   ├── attendance/             # 근태 — 분산락 + 비관적 락 + 멱등성
│   ├── chat/                   # 실시간 채팅 (WebSocket/STOMP)
│   ├── checklist/              # 작업 체크리스트
│   ├── global/                 # config · security · error · file · util
│   ├── member/                 # 회원 · 인증 (JWT)
│   ├── rag/                    # ── 벡터 검색 파이프라인 ──
│   │   ├── chunking/           #    문장 경계 기반 청킹
│   │   ├── model/              #    DocumentChunk · SourceType · Visibility
│   │   ├── repository/
│   │   └── service/            #    Indexing · Embedding · Retrieval · RagChat
│   ├── safetyCourse/           # 안전교육
│   └── worklog/                # 작업일지 + 댓글
├── src/main/resources/
│   ├── db/migration/           # Flyway — 스키마 전체가 여기 있다
│   ├── db/seed/                # 표본 데이터 (seed 프로파일 전용)
│   ├── application.properties
│   └── application-seed.properties
├── compose.yaml
└── Dockerfile
```

---

## API

전체 명세는 기동 후 `/swagger-ui.html`에서 볼 수 있다.

<details>
<summary><b>인증 · 회원</b></summary>

| Method | Endpoint | 설명 |
|:---|:---|:---|
| `POST` | `/api/member/signup` | 회원가입 (201, `{userId}`) |
| `POST` | `/api/member/login` | 로그인 · JWT 발급 |
| `POST` | `/api/member/refresh` | 토큰 갱신 (리프레시 토큰 회전) |
| `POST` | `/api/member/logout` | 로그아웃 (토큰 무효화) |
| `DELETE` | `/api/member/{userId}` | 회원 탈퇴 (본인만) |

`/member/*`도 앱이 옮겨 갈 때까지 같은 곳으로 간다.

</details>

<details>
<summary><b>근태 · 휴가</b></summary>

| Method | Endpoint | 설명 |
|:---|:---|:---|
| `POST` | `/api/attendance/in` | 출근 — 분산락 + 비관적 락. 근무일·지각은 교대 기준(야간조는 정오 이전이 전날 근무일, ADR-0010) |
| `POST` | `/api/attendance/out` | 퇴근 — 날짜가 아니라 열린 출근 기록을 닫는다. 출근 뒤 16시간이 지난 기록은 409 |
| `GET` | `/api/attendance?from=&to=` | 개인 근태 기록 조회 (기간, 기본 최근 31일, 최대 366일) |
| `GET` | `/api/attendance/admin/daily-summary?date=&shipYardArea=&workShift=` | 구역·날짜 인원 집계 (관리자) — 인원/출근/퇴근/지각/휴가/병결/결근 |
| `POST` | `/api/absence/requests` | 휴가 신청 (증빙 파일 첨부) |
| `GET` | `/api/absence/requests` | 내 휴가 신청 목록 |
| `PATCH` | `/api/absence/requests/{requestId}/cancel` | 내 신청 취소 — PENDING은 언제나, APPROVED는 시작일 전까지(연차 환급·휴가 근태 행 삭제) |
| `GET` | `/api/absence/admin/requests` | 전체 신청 목록 (관리자) |
| `PATCH` | `/api/absence/admin/requests/{requestId}/approve` | 승인 → **근태 자동 반영** |
| `PATCH` | `/api/absence/admin/requests/{requestId}/cancel` | 승인 철회 (시작일 전까지) → 환급·근태 되돌림 |
| `PATCH` | `/api/absence/admin/requests/{requestId}/reject` | 반려 |

</details>

<details>
<summary><b>작업일지 · 댓글</b></summary>

| Method | Endpoint | 설명 |
|:---|:---|:---|
| `GET` | `/api/work-logs` | 목록 조회 (페이징). `?status=PENDING` 등 검토 상태 필터 |
| `POST` | `/api/work-logs` | 작성 (이미지 첨부) |
| `POST` | `/api/work-logs/stt` | **음성 파일 기반 작성 (STT)** |
| `GET` | `/api/work-logs/search` | 키워드 검색 |
| `GET` | `/api/work-logs/others/{targetUserId}` | 다른 사용자의 일지 조회 |
| `PUT` | `/api/work-logs/{logId}` | 수정 |
| `DELETE` | `/api/work-logs/{logId}` | 삭제 |
| `PATCH` | `/api/work-logs/admin/{logId}/approve` | 승인 (관리자). 작성자가 수정하면 다시 PENDING |
| `PATCH` | `/api/work-logs/admin/{logId}/reject` | 반려 (관리자) |
| `GET` | `/api/work-logs/{logId}/comments` | 댓글 목록 |
| `POST` | `/api/work-logs/{logId}/comments` | 관리자 피드백 작성 |
| `PUT` | `/api/work-logs/{logId}/comments/{commentId}` | 댓글 수정 |
| `DELETE` | `/api/work-logs/{logId}/comments/{commentId}` | 댓글 삭제 |

</details>

<details>
<summary><b>AI 연동</b></summary>

| Method | Endpoint | 설명 |
|:---|:---|:---|
| `POST` | `/api/ai/chatbot` | **RAG 챗봇** — 벡터 검색 결과를 근거로 주입 |
| `POST` | `/api/ai/translate/{logId}` | 작업일지 다국어 번역 |
| `POST` | `/api/ai/rt-translate` | 실시간 음성 번역 |

</details>

<details>
<summary><b>실시간 채팅</b></summary>

| 구분 | Endpoint | 설명 |
|:---|:---|:---|
| `STOMP` | `/ws` | WebSocket 연결 — `CONNECT`에서 JWT 검증 |
| `STOMP` | `/chat/message` | 메시지 전송 |
| `POST` | `/api/chat/room` | 채팅방 생성 |
| `GET` | `/api/chat/rooms` | 참여 중인 방 목록 (안읽음 수 포함) |
| `GET` | `/api/chat/room/{roomId}` | 방 상세 |
| `PUT` | `/api/chat/room/{roomId}` | 방 정보 수정 |
| `GET` | `/api/chat/room/{roomId}/messages` | 대화 내역 (무한 스크롤) |
| `GET` | `/api/chat/room/{roomId}/messages/search` | 대화 내 검색 |
| `DELETE` | `/api/chat/room/leave/{roomId}` | 나가기 |
| `DELETE` | `/api/chat/room/{roomId}` | 방 삭제 |

</details>

<details>
<summary><b>안전교육 · 체크리스트</b></summary>

| Method | Endpoint | 설명 |
|:---|:---|:---|
| `GET` | `/api/safety/user/courses` | 교육 과정 목록 |
| `GET` | `/api/safety/user/courses/search` | 과정 검색 |
| `GET` | `/api/safety/user/training/uncompleted` | 미이수 항목 |
| `PATCH` | `/api/safety/user/training/complete` | 이수 처리 |
| `POST` · `PUT` · `DELETE` | `/api/safety/admin/courses...` | 과정 관리 (관리자) |
| `POST` | `/api/checklist/user/runs` | 점검 회차 열기 (QR/NFC 직후, 멱등 — 12시간 안의 내 열린 회차면 200, 새로 열면 201) |
| `GET` | `/api/checklist/user/runs/{runId}` · `/runs?from=&to=` | 회차 조회(항목별 상태) · 내 회차 목록 |
| `PATCH` | `/api/checklist/user/runs/{runId}/items/{itemId}` | 항목 체크/해제 (append-only, 닫힌 회차 409) |
| `PATCH` | `/api/checklist/user/runs/{runId}/complete` | 점검 완료 — 전 항목 체크여야 (아니면 409) |
| `GET` | `/api/checklist/user/checklists?equipmentId=&phase=` | [옛 경로] 템플릿 + 내 열린 회차 상태 (`myOpenRunId`) |
| `PATCH` | `/api/checklist/user/checklists/{checklistId}/items/{itemId}/check` | [옛 경로] 내 열린 회차에 기록, 없으면 연다 |
| `POST` · `PUT` · `DELETE` | `/api/checklist/admin/checklists...` | 체크리스트 관리 (관리자). 점검 기록이 있는 항목은 DELETE가 퇴역(`retiredAt`)이고 문구 수정은 409 |
| `GET` | `/api/checklist/admin/runs?date=&equipmentId=&userId=&status=` · `/runs/{runId}` | 하루치 점검 회차 목록(장비·점검자·상태 필터) · 상세 (관리자) |

</details>

<details>
<summary><b>운영 · 관측</b></summary>

| Method | Endpoint | 접근 | 설명 |
|:---|:---|:---|:---|
| `GET` | `/actuator/health` | **익명** | UP/DOWN. 로드밸런서·compose 헬스체크용. 세부 항목은 인증 시에만 |
| `GET` | `/actuator/metrics` | 관리자 | 힙·GC·HikariCP 커넥션 풀 |
| `GET` | `/actuator/info` | 관리자 | 빌드 버전과 **커밋 해시** — 지금 도는 코드가 무엇인지 |

모든 응답에 `X-Trace-Id`가 실린다. 요청에 같은 헤더를 보내면 그 값을 이어 쓰고,
AI 경로는 본문의 `traceId`가 우선한다 — `chat_history.trace_id`와 로그를 같은 ID로 묶기 위해서다.

</details>

---

## 문서 — 이 저장소에서 가장 중요한 부분

기능 코드보다 **왜 그렇게 만들었는가**의 기록이 더 많다.

| 문서 | 내용 |
|---|---|
| [`docs/adr/`](docs/adr) | 결정 기록 — 동시성, 성능 백로그, 검색 도메인, 스케일링, pgvector, 코퍼스 보존, 채팅 정합성, Redis 장애 정책 |
| [`docs/SERVICE-SCALE-ASSUMPTIONS.md`](docs/SERVICE-SCALE-ASSUMPTIONS.md) | 규모 가정과 **실측값**. 가정이 틀렸을 때 그 기록도 남긴다 |
| [`docs/WORK-BACKLOG.md`](docs/WORK-BACKLOG.md) | 발견된 결함과 우선순위 |
| [`docs/PROJECT-SCOPE.md`](docs/PROJECT-SCOPE.md) | 범위와 경계 |
| [`docs/BOOK-APPLICATION-POINTS.md`](docs/BOOK-APPLICATION-POINTS.md) | 책 목차를 코드에 대조해 찾은 적용 지점과 이슈 |
| [`docs/RAG-IMPROVEMENT-PLAN.md`](docs/RAG-IMPROVEMENT-PLAN.md) | RAG 고도화 — 이미 잰 것과 남은 것, 순서 |

### 측정이 가설을 뒤집은 기록

실사용자는 없다. 그래서 잰 것은 **사용자 분포가 없어도 참/거짓이 갈리는 메커니즘**이고
(설정이 먹는가, 병목이 어디인가), 분포에 의존하는 값은 `[측정 필요]`로 남겨 파일럿에서 채운다 —
왜 그렇게 갈랐는지는 [`SERVICE-SCALE-ASSUMPTIONS.md` 1-1](docs/SERVICE-SCALE-ASSUMPTIONS.md#1-1-그러면-왜-사용자-없이-재는가-2026-09-19-97).

이 프로젝트에서 반복적으로 확인한 것은 **"설정은 있는데 안 먹는다"** 는 부류의 결함이다.

| 무엇 | 어떻게 드러났나 |
|---|---|
| **병목이 DB가 아니었다** | 브루트포스 10만 청크 5,165ms. `EXPLAIN`으로 보니 병목의 **81%가 클라이언트 전송**이었다. 인덱스를 만들기 전에 **계산 위치만 DB로 옮겨 약 70배**(5,165ms → 57ms). HNSW는 그다음이었다 |
| **Elasticsearch를 도입하지 않았다** | ADR-0003이 언어별 analyzer로 다국어 검색을 계획했으나, 다국어 임베딩이 같은 요구를 먼저 충족해 **도입 근거가 사라졌다.** 취소 이유를 근거와 함께 남겼다 |
| **JDBC 배치가 안 먹고 있었다** | 설정은 켜져 있었는데 `IDENTITY` 전략이 막고 있었다. DB가 센 값으로 확인 |
| **`ddl-auto=update`가 실패를 삼켰다** | DDL 실패를 로그만 남기고 기동을 막지 않아 **테이블 없이 정상 기동한 것처럼** 보였다 → Flyway + `validate`로 전환 |
| **검증 장치 셋을 통과한 버그** | `@Lob`이 PgJDBC에서 작업일지 읽기를 **통째로** 깨뜨리고 있었다. `validate`도, 스키마 테스트도, 테스트 106개도 전부 통과했다 — **데이터가 없어서** 아무도 몰랐다 |
| **`JAVA_OPTS`가 적용된 적이 없었다** | `ENTRYPOINT`가 exec 형식이라 변수를 참조하지 않는다. 메모리 산정 문서 전체가 틀린 전제 위에 있었다 |
| **문서의 처리량이 4~13배 틀렸다** | "12ms/건"이 실제 코퍼스에서는 46~153ms/건. **청크 길이가 처리량을 지배한다** |

> 값어치 있는 것은 "무엇을 만들었나"가 아니라 **"무엇이 틀렸다는 걸 어떻게 알았나"** 라고 보고,
> 그 과정을 지우지 않고 문서에 남긴다. 측정이 자기 가설을 뒤집은 기록이 여러 건 있다.

---

## 알려진 제약

정직하게 남긴다. 자세한 내용과 우선순위는 [`docs/WORK-BACKLOG.md`](docs/WORK-BACKLOG.md)에 있다.

- **HNSW 설정은 반영했지만 반영 뒤 재측정은 아직이다** — ADR-0006 8-4가 정한 `iterative_scan=relaxed_order`(#191)와
  `ef_search=100`을 커넥션 초기화 SQL로 모든 연결에 건다. 두 값 모두 합성 코퍼스에서 세션 변수로 잰 것이라,
  서비스 코퍼스에서 플래너가 여전히 HNSW를 고르는지와 지연은 다시 재지 않았다(#180)
- **recall 수치는 하한선이다** — 생성 코퍼스는 문형이 여섯 개뿐이라 실제보다 조밀하다.
  "켜도 되는가"의 판단에는 쓸 수 있어도 "recall이 몇 퍼센트인가"의 답으로 인용하면 안 된다
- **배포가 무중단이 아니다** — main 머지가 CI를 거쳐 커밋 해시 태그로 배포되고 헬스 실패 시 되돌아가지만
  ([`docs/OPERATIONS-DEPLOY.md`](docs/OPERATIONS-DEPLOY.md)), 앱 컨테이너가 하나라 기동하는 수십 초 동안 502다.
  운영 호스트에서 이 파이프라인이 실제로 돈 기록은 아직 없다
- **채팅 정합성** — 읽음 판정이 시각 기준이라 단조 증가 ID 기준으로 옮겨야 한다
- **관측이 "물어볼 수 있는" 단계까지다** — Actuator로 헬스·메트릭·빌드 정보를 답하고 로그에
  `traceId`가 붙지만, **시계열 수집(Prometheus)과 구조적 로깅은 없다.** 알람도 없다
- **추적 ID가 리액티브 경로에서 끊긴다** — MDC가 `ThreadLocal`이라 `/api/ai/rt-translate`의
  WebClient 호출 이후 로그에는 추적 ID가 없다
