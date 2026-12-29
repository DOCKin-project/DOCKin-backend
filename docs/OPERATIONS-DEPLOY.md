# 배포 — main 머지가 곧 배포다

- 작성: 2026-11-26
- 닫는 항목: `PRODUCTION-READINESS.md` R2(CD)·R3(환경 분리)·R5(롤백)·R7(graceful shutdown), R4(시크릿)는 절반
- 파일: `Jenkinsfile`, `jenkins/`, `scripts/ci/`, `scripts/deploy/deploy.sh`, `src/main/resources/application-prod.properties`, `ProdProfileGuard`

---

## 1. 흐름

```
PR          → 빠른 검사 → 테스트 → 빌드 → 스모크 테스트
main 머지   → 위 단계 → <DOCKER_USERNAME>/dockin-app:<커밋 해시> 푸시 → 사람 승인
            → compose.yaml·nginx·deploy.sh를 호스트로 복사 → deploy.sh <커밋 해시>
            → 호스트: 앱 컨테이너만 교체 → 헬스 대기 → healthy면 .env의 IMAGE_TAG 갱신 / 아니면 직전 태그로 되돌림
```

- 2026-12-29에 GitHub Actions(`ci.yml`·`cd.yml`)에서 Jenkins로 옮겼다. 정의는 저장소 루트의 `Jenkinsfile`.
- 태그는 `git rev-parse --short HEAD`다. `build.gradle`의 buildInfo가 같은 명령을 쓰므로 `/actuator/info`의 `build.commit`과 이미지 태그가 같은 글자다.
- 빠른 검사: Flyway 버전 중복, 셸 문법, compose·nginx 설정. 스모크: 빌드한 이미지를 빈 DB·Redis 옆에 prod 프로파일로 띄워 health 확인.
- 시간을 재는 테스트 둘(`ChatLatencyMeasurementTest`, `MessageIdCommitOrderMeasurementTest`)은 파이프라인에서 돌지 않는다(#261). 손으로: `./gradlew test -PincludeMeasurement`.
- main 빌드가 실패하면 이슈가 열리고 다시 통과하면 닫힌다.

## 2. 처음 한 번 — Jenkins와 호스트 준비

```bash
cp jenkins/.env.example jenkins/.env   # 값을 채운다
docker compose -f jenkins/compose.yaml up -d --build
# http://127.0.0.1:8090  (admin / JENKINS_ADMIN_PASSWORD)
```

- `GITHUB_TOKEN`이 있어야 PR을 찾고 커밋 상태를 표시한다. 5분마다 훑는다(로컬이라 웹훅을 못 받는다).
- **이 머신이 꺼져 있으면 CI도 CD도 돌지 않고, PR에 검사 표시가 안 붙는다.** GitHub Actions 때와 가장 다른 점이다.
- 도커 소켓을 마운트하므로 Jenkins 관리자 = 호스트 관리자다. 127.0.0.1에만 열고, fork PR은 빌드하지 않는다. 외부에 노출하지 않는다.
- GitHub Secrets에 있던 값은 다시 읽을 수 없다. `jenkins/.env`에 새로 적는다. `EC2_HOST`가 비면 배포 단계만 건너뛴다. `EC2_HOST_KEY`는 이제 필수다.

**호스트의 `.env`** — `.env.example`의 값 전부에 더해:

```
SPRING_PROFILES_ACTIVE=prod
CORS_ALLOWED_ORIGINS=https://실제-도메인
```

둘 중 하나라도 없으면 `deploy.sh`가 아무것도 건드리지 않고 끝난다. `IMAGE_TAG`·`PREVIOUS_IMAGE_TAG`·`DOCKIN_IMAGE`는 `deploy.sh`가 적는다.

**첫 배포 전에 호스트에서 확인할 것** — 2026-02 이후 호스트 상태를 아무도 보지 않았다.
1. `docker compose version`이 v2인가(v1이면 `deploy.resources` 메모리·CPU 상한이 무시된다. 스크립트가 경고한다)
2. 배포 디렉터리 이름이 그대로인가 — compose 프로젝트 이름이 디렉터리 이름에서 나오고, DB 볼륨 이름(`<프로젝트>_dockin_db_data`)이 거기 붙는다. 디렉터리를 바꾸면 **빈 DB로 뜬다**
3. 백업이 최근 것인가(`OPERATIONS-BACKUP.md`)

## 3. 환경 분리

| 프로파일 | 어디서 | 다른 점 |
|---|---|---|
| (없음) | 로컬 | Swagger 열림, CORS 기본값 localhost |
| `seed` | 로컬 | 표본 데이터. **prod와 같이 켜면 기동 거부**(`ProdProfileGuard`) |
| `prod` | 운영 | Swagger·API 문서 404, CORS 기본값 없음(없으면 기동 실패), 챗봇 스텁 고정 off, 기동 직후 색인 off |

- staging은 만들지 않았다. 서버가 한 대라 둘 자리가 없다. 생기면 `application-prod.properties`를 복사해 시작하고, 이 표에 행을 더한다.
- 이전에는 compose가 `SPRING_PROFILES_ACTIVE=secret`을 줬는데 `application-secret.properties`가 없었다 — 운영과 로컬이 같은 설정이었다.
- 시크릿(R4): 호스트 `.env`에만 있고 CD는 보내지 않는다. **누가 어떻게 바꾸는가**: SSH로 들어가 `.env`를 고친 뒤 `bash scripts/deploy/deploy.sh <현재 태그>`가 아니라 `docker compose -f compose.yaml up -d dockin-app`(설정만 다시 읽음). SSM Parameter Store로 옮기는 것은 남았다.

## 4. 하지 않는 것

- **무중단이 아니다.** `container_name`이 고정이라 옛 컨테이너를 내려야 새 것이 뜬다. 기동 동안(수십 초) 502. 배포는 사용이 적은 시간에. 블루-그린은 nginx upstream 둘 + 이름 없는 컨테이너가 필요하다 — 파일럿에서 배포 중 502가 실제로 문제가 되면 한다.
- **인프라 컨테이너를 바꾸지 않는다.** `--no-deps`로 앱만 바꾸고, 마지막에 빠진 컨테이너를 올릴 때도 `--no-recreate`를 쓴다(#270). compose.yaml에서 DB·Redis·임베딩 설정을 바꿨으면, 복사는 Jenkins가 하지만 적용은 사람이 `docker compose -f compose.yaml up -d --no-deps <서비스>`로 한다(DB 재시작을 자동으로 하지 않기 위해). 적용이 밀린 서비스는 배포 로그에 `경고: … 적용하지 않았다`로 찍힌다(`.env`에 `RERANK=on`이면 `-f compose.rerank.yaml`도 붙인다).
- **마이그레이션을 따로 돌리지 않는다**(PRODUCTION-READINESS D4). 인스턴스가 하나라 기동 시 Flyway가 한 번만 돈다. 둘이 되면 배포 단계에 `flyway migrate`를 먼저 넣는다.

- **nginx는 예외다**(#271). 상태가 없어, `nginx/`의 파일이나 compose의 nginx 정의가 바뀌면 `deploy.sh`가 `nginx -t`로 검사한 뒤 다시 만든다(1초 안팎 끊기고 WebSocket은 다시 붙는다). 검사에 실패하면 옛 nginx를 그대로 두고 배포를 실패로 끝낸다 — 앱은 이미 바뀐 상태다. 마지막으로 적용한 설정은 `.env`의 `NGINX_CONF_HASH`에 남는다.

## 5. 롤백

**롤백은 이미지만 되돌린다.** `compose.yaml`과 `nginx/`는 호스트에 새 것이 남는다. 설정을 되돌리려면 main에서 그 커밋을 revert해 다시 배포한다.

```bash
# 호스트에서
bash scripts/deploy/deploy.sh --status      # 현재·직전 태그, 최근 이력
bash scripts/deploy/deploy.sh --rollback    # 직전 태그로
bash scripts/deploy/deploy.sh 1a2b3c4       # 특정 태그로
```

또는 Jenkins → dockin → main → Build with Parameters의 `DEPLOY_TAG`에 태그를 넣는다(빌드 없이 그 이미지로 배포).

**마이그레이션이 이미 돌았으면** — 되돌리지 않는다(전진 수정). 옛 이미지가 새 스키마 위에서 뜨려면 두 가지가 필요하다.
1. Flyway가 "DB에만 있는 더 높은 버전"을 허용해야 한다 → `spring.flyway.ignore-migration-patterns`에 `*:future`(Flyway 기본값인데 `repeatable:missing`을 적으면서 사라져 있었다. 2026-11-26 복구)
2. Hibernate `validate`가 통과해야 한다 → 컬럼·테이블 **추가**는 괜찮고, **삭제·이름 변경·NOT NULL 추가**는 옛 코드를 깨뜨린다. 그런 변경은 두 번에 나눈다: 먼저 새 코드가 안 쓰게 배포, 다음 배포에서 스키마 제거.

## 6. 배포가 실패했을 때

| 증상 | 의미 | 할 일 |
|---|---|---|
| 배포 단계 "건너뛴다" | `jenkins/.env`의 `EC2_HOST`가 비었음 | 의도한 것이면 그대로. 이미지는 푸시됐다 |
| "SPRING_PROFILES_ACTIVE가 prod가 아니다" | 호스트 `.env` 미비 | 2절 |
| "…로 복구됨" | 새 이미지가 healthy가 안 됐고 직전 것으로 돌아갔다 | 빌드 로그에 컨테이너 마지막 80줄이 있다. 서비스는 옛 버전으로 돈다 |
| "복구도 실패" | 직전 이미지도 안 뜬다 — 대개 DB·Redis 쪽 | `docs/db/incident-response.md`. `docker compose -f compose.yaml ps`부터 |

이력은 호스트의 `deploy-history.log`에 한 줄씩 남는다.

## 7. 재순위 켜기·끄기 (ADR-0013 2단계 4)

**모델: `cross-encoder/mmarco-mMiniLMv2-L12-H384-v1`(118M).** 운영이 CPU라 고른 모델이다.

| | 값 | 근거 |
|---|---|---|
| 품질 (vector 대비 Hit@5) | ko +0.08 · en +0.02 · vi +0.05, P@5 +0.10 · +0.05 · +0.12 | `measure/search-eval/rerank-models-2026-11-28`(#227) |
| CPU 지연 (CPU 2개, 후보 20개) | p50 0.56초, 최대 0.8초 | 같은 측정. 검색 SLO 2초(SLO 3-5) 안 |
| 메모리 | 최대 1.66GB, 평소 0.86GiB → 상한 2G | 같은 측정(`memory.peak`) |

- 더 큰 `BAAI/bge-reranker-v2-m3`(568M)는 품질이 조금 낫지만(ko +0.11, #220) CPU에서 후보 20개 8.4~10.7초라 쓰지 않는다(#223). GPU 호스트가 생기면 다시 본다.
- 영어는 거의 안 오른다(+0.02). 영어는 번역본 색인(ADR-0015)으로 푼다.
- 합성 코퍼스·검수 없는 질문으로 잰 값이다. 켠 뒤 실제 사용에서 `chat_history`로 확인한다.

**스위치는 호스트 `.env`의 한 줄이다.** 코드 기본값은 꺼짐이다 — 로컬·CI·재순위 서버가 없는 호스트에서는 그대로 꺼져 있다.

```
RERANK=on
```

있으면 `deploy.sh`가 `compose.rerank.yaml`을 같이 읽는다. 재순위 서버(`dockin-reranker`, TEI CPU, mMiniLM)를 띄우고 앱에 `RAG_SEARCH_RERANK_ENABLED=true`를 준다. 다음 배포 때 적용되고, 바로 적용하려면 현재 태그로 한 번 더 부른다.

```bash
bash scripts/deploy/deploy.sh "$(grep ^IMAGE_TAG= .env | cut -d= -f2)"   # 같은 태그면 "할 일 없음" — 그때는:
docker compose -f compose.yaml -f compose.rerank.yaml up -d dockin-reranker dockin-app
bash scripts/deploy/deploy.sh --status    # "재순위: 켜짐"
```

**켜기 전에 호스트에서 볼 것**

1. **메모리.** 재순위 서버 상한이 2G다(최대 1.66GB). 지금 상한 합(앱 1G·DB 1G·임베딩 2G·nginx·Redis 각 100M ≈ 4.2G)에 더하면 약 6.2G다. `free -g`로 총량을 보고, 모자라면 켜지 않는다 — 같은 호스트의 DB가 같이 죽는다. 호스트 사양은 2026-02 이후 아무도 확인하지 않았다(2절).
2. **디스크.** 모델 가중치가 약 0.5G(`reranker_cache` 볼륨). 처음 한 번 받는다.
3. **compose v2.** v1이면 `deploy.resources` 상한이 무시되어 3G 상한도 없다(2절 1번).

**재순위 서버가 없거나 느리면:** `RerankClient`가 빈 값을 주고 `RetrievalService`가 재순위 전 순서로 답한다. 예외는 없다. 처음 기동해 모델을 받는 몇 분 동안도 그렇다. 응답 타임아웃은 5초(`external-api.reranker.response-timeout-ms`)라 서버가 멈춰 있으면 질문마다 최대 5초가 붙는다 — 그때는 끈다.

**지연:** 질문당 약 0.6초가 검색에 더해진다(위 표, CPU 2개 기준 — 운영 i3-6100에서는 다시 본다). 켠 뒤에는 챗봇 지연을 SLO 표와 대조한다.

**끄기:** `.env`에서 `RERANK=on` 줄을 지우고 `docker compose -f compose.yaml up -d dockin-app`(앱 설정만 다시 읽어 플래그가 꺼진다). 재순위 컨테이너는 남으므로 `docker stop dockin-reranker && docker rm dockin-reranker`.
