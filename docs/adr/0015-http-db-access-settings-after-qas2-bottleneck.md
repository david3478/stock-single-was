# ADR 0015. QAS 2 병목 진단 결과: Nginx 연결 재사용, Tomcat 스레드 50, MySQL 드라이버 권장 설정을 채택한다

- 상태: 채택 (2026-11-28). 저장소 반영은 이 ADR 뒤 별도 커밋에서 한다.
- 관련: ADR 0004(커넥션 풀 크기), ADR 0011(Nginx 설정), ADR 0012(측정 환경), `docs/measurement/qas2-run1.md`, `docs/measurement/qas2-steps.md`
- ADR 0011의 Nginx → 앱 전달 방식(`proxy_pass`에 변수를 써서 요청마다 이름 찾기)을 이 ADR의 upstream 방식으로 바꾼다. 나머지 0011 결정은 그대로다.

## 맥락

QAS 2(주문 초당 1,000 + 계좌 조회 초당 9,000) 1회차에서 앱이 초당 1,303건밖에 처리하지 못했다.
부하를 목표의 10%(초당 1,000)까지 줄여도 처리량이 초당 약 560~690건에서 멈췄다. 진단 결과(`qas2-steps.md`):

- **병목은 앱 EC2(`m7i.large`, 2 vCPU)의 CPU다.** CPU 유휴가 0~8%이고 생성기와 DB에는 여유가 있었다.
- **DB 서버는 병목이 아니다.** 실행 중 쿼리 평균 약 2.6개(진단 연결 1개 포함), 쿼리당 DB 시간 약 0.8ms(Little의 법칙), RDS CPU 최대 26%.
- **우리 코드가 쓰는 CPU는 약 2%다.** CPU는 요청마다 드는 처리(Tomcat·Spring)와 JDBC 드라이버에 쓰였다.
- 낭비로 확인된 것 세 가지:
  1. Nginx가 앱에 **요청마다 새 TCP 연결**을 맺고 끊었다. 커널 CPU 22%, Tomcat 연결 닫기 잠금 경합(`SelectorImpl.cancel`, 평균 약 400ms 대기).
  2. **Tomcat 스레드 200개가 코어 2개에서 과밀**했다. 요청 처리 스레드가 실행보다 CPU 차례를 약 27배 오래 기다렸고,
     잠금을 쥔 스레드가 밀려나 다른 스레드가 수백 ms씩 기다렸다(잠금 호송). 커넥션 풀 대기(평균 39~88ms)도 이 결과였다.
  3. **MySQL 드라이버가 문장을 실행할 때마다 SQL을 다시 해석**했다(`cachePrepStmts` 기본값 꺼짐). JFR CPU 표본의 32%가 드라이버였다.

## 결정

| 항목 | 변경 | 위치 |
|---|---|---|
| ① Nginx → 앱 연결 재사용 | `upstream app_backend { zone 64k; resolver 127.0.0.11 valid=10s; server app:8080 resolve; keepalive 64; }`, `/api/`와 SSE 모두 `proxy_pass http://app_backend; proxy_http_version 1.1; proxy_set_header Connection "";` | `frontend/nginx.conf` |
| ② Tomcat 최대 스레드 | 200(기본) → **50**. 환경 변수로 바꿀 수 있게 둔다(`TOMCAT_THREADS_MAX`, 기본 50) | `application.yaml` |
| ③ MySQL 드라이버 권장 설정(HikariCP 문서) | `cachePrepStmts=true`, `prepStmtCacheSize=250`, `prepStmtCacheSqlLimit=2048`, `useServerPrepStmts=true`, `useLocalSessionState=true`, `elideSetAutoCommits=true`, `cacheResultSetMetadata=true`, `cacheServerConfiguration=true`, `maintainTimeStats=false` | `deploy/compose.yml`의 `DB_URL`, `application-local.yaml` |

채택하지 않는다:

- **백분위 히스토그램 끄기.** 처리량 +1%로 측정 오차 범위이고, 끈 뒤에도 지표 수집(Micrometer)이 CPU 5.3%를 써서 비용은 히스토그램 구간이 아니라 요청마다 타이머를 기록하는 데 있다.
  서버 쪽 p99는 운영 감시에 필요하므로 켜 둔다.
- **DB 연결 TLS 끄기.** 암호화가 CPU를 쓰지만(JFR에서 관찰) 보안을 낮추므로 하지 않는다.

## 근거

예열(초당 300건 150초, 밀린 작업 비운 뒤) 후 10% 부하, 설정을 하나씩 겹쳐 적용해 쟀다(`qas2-steps.md`).

| 설정 | 처리량(초당) | 응답 p50 | 체결 알림 p50 | 커널 CPU | 커넥션 획득 대기 | T2 평균 |
|---|---|---|---|---|---|---|
| 기준 | 692 | 402ms | 13.5s | 22% | 39ms | 65ms |
| + ① 연결 재사용 | 775 | 320ms | 15.3s | 8% | 52ms | 69ms |
| + ② 스레드 50 | 833 | 24ms | 7.3s | 8% | 3.3ms | 65ms |
| + ③ 드라이버 설정 | 863 | 6.2ms | 3.1s | 8% | 2.3ms | 49ms |
| (+ 히스토그램 끄기, 채택 안 함) | 873 | 4.8ms | 1.6s | 9% | 2.0ms | 45ms |

- ①은 커널 몫을 없앴다(22% → 8%). 처리량이 12%만 는 것은 줄어든 CPU를 Java 실행이 가져갔기 때문이다.
- ②는 과밀을 풀어 커넥션 대기(52ms → 3.3ms)와 잠금 경합 대기(399ms → 89ms)를 거의 없앴다. 50은 "커넥션 풀 30 + 대기 여유"로 잡은 값이고 다른 값은 재지 않았다.
- ③은 드라이버 몫을 32% → 23%로 줄였고 응답·알림·T2를 줄였다. DB `Com_stmt_prepare` 640회 대 `Com_stmt_execute` 36만 회로 준비한 문장이 재사용됨을 확인했다.
- ①~③ 모두 운영에서 흔히 쓰는 설정이다. ①은 Nginx 1.27.3 이상의 upstream `resolve`로, 앱 컨테이너 IP가 바뀌어도 다시 찾는 ADR 0011의 성질을 유지한다.

## 결과와 비용

- 10% 부하 처리량 692 → 863(+25%), 요청 하나의 CPU 약 2.9ms → 2.1ms. **그래도 2 vCPU 한 대로는 QAS 2 목표(초당 1만)에 크게 못 미친다.**
  남은 CPU는 요청마다 드는 프레임워크 처리(Tomcat + Spring 약 58%)와 드라이버(약 23%)이고, 설정으로 더 줄일 여지는 작다.
- ②: 동시에 처리하는 요청이 50개로 제한된다. 그 이상은 Tomcat 접속 대기열에서 기다린다. SSE 연결은 비동기라 스레드를 잡지 않는다.
- ③: 연결마다 문장 캐시 메모리와 DB 쪽 준비된 문장이 생긴다(연결 30개, 문장 수십 종류).
- ①: Tomcat 기본 `maxKeepAliveRequests=100`이라 Nginx → 앱 연결은 100요청마다 새로 맺는다. 바꾸지 않았다.

## 검증

- 저장소 반영 뒤 로컬에서 `.\gradlew test`, 로컬 스택으로 Nginx → 앱 연결 재사용(TIME_WAIT 0)과 SSE 동작을 확인한다.
- AWS에서 같은 조건(예열 후 10%)으로 다시 재서 이번 표의 "+ ③" 행과 비슷한지 확인한다. 이번 값은 측정 전용 덧씌움 설정으로 잰 것이다.

## 재검토 조건

- 측정 구간 내내 JIT 컴파일이 CPU 약 15%(0.3코어)를 썼다. 75초 측정이 짧아 덜 데워진 값일 수 있다. 긴 측정에서 처리량이 크게 오르면 이 ADR의 수치를 고친다.
- T2(약 45~49ms)는 종목 워커가 CPU 차례를 기다리는 시간이 대부분이다. CPU 여유가 생겼을 때 T2가 종목당 목표(초당 100건, 10ms 이하)를 막는 다음 병목인지 다시 본다.
- QAS 2 목표를 맞추려면 다음 단계(앱 서버 수평 확장, 더 큰 인스턴스, 더 가벼운 처리 스택이나 프로토콜)가 필요하다. 이는 "단일 WAS 기준선" 다음의 설계 결정이므로 별도 ADR로 다룬다.
