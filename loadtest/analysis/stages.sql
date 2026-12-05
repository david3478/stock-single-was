-- 측정 대상 주문의 지연을 단계별로 나눈다(classify.sql 뒤에 실행. measure.orders_cls를 쓴다).
--   { echo "SET @run = 'r1', @offset_ms = <RDS 시각 - 생성기 시각 ms>;"; cat stages.sql; } | mysql ...
-- 시각 네 개: 보낸 시각(k6, 생성기 시계), 주문 INSERT(orders.created_at, RDS 시계), 체결 알림 INSERT(notifications.created_at, T2 안, RDS 시계),
-- 받은 시각(수집기, 생성기 시계). DB 시각은 @offset_ms를 빼서 생성기 시계로 맞춘다. 시각 열은 UTC로 저장된다(앱 세션 UTC).
--   접수 = 보낸 시각 → 주문 INSERT       : HTTP 처리 + 커넥션 대기 + T1 앞부분
--   체결 대기 = 주문 INSERT → 알림 INSERT : T1 커밋 + 종목 대기열 대기 + 체결 계획 + T2 앞부분
--   알림 = 알림 INSERT → 받은 시각        : T2 나머지·커밋 + SSE 신호·전송
SET time_zone = '+00:00';

DROP TABLE IF EXISTS measure.stages;
CREATE TABLE measure.stages AS
SELECT q.seq, q.symbol_code, q.sent_ms, q.fill_recv_ms,
       ROUND(UNIX_TIMESTAMP(o.created_at) * 1000) - @offset_ms AS order_ins_ms,
       (SELECT ROUND(UNIX_TIMESTAMP(MIN(n.created_at)) * 1000) FROM stock_single_was.notifications n
         WHERE n.account_id = q.account_id AND n.order_id = q.order_id AND n.trade_id IS NOT NULL) - @offset_ms AS fill_ins_ms
FROM measure.orders_cls q
JOIN stock_single_was.orders o ON o.id = q.order_id
WHERE q.judged AND q.cls = 'A';

ALTER TABLE measure.stages ADD COLUMN accept_ms BIGINT, ADD COLUMN wait_ms BIGINT, ADD COLUMN notify_ms BIGINT;
UPDATE measure.stages SET accept_ms = order_ins_ms - sent_ms, wait_ms = fill_ins_ms - order_ins_ms, notify_ms = fill_recv_ms - fill_ins_ms;

SELECT '1. 단계별 지연 ms(A, 최근접 순위)' AS section, stage, COUNT(*) AS n,
       MAX(CASE WHEN rn = CEIL(n * 0.50) THEN v END) AS p50,
       MAX(CASE WHEN rn = CEIL(n * 0.95) THEN v END) AS p95,
       MAX(CASE WHEN rn = CEIL(n * 0.99) THEN v END) AS p99,
       MIN(v) AS min_v, MAX(v) AS max_v, ROUND(AVG(v)) AS avg_v
FROM (SELECT stage, v, ROW_NUMBER() OVER (PARTITION BY stage ORDER BY v) rn, COUNT(*) OVER (PARTITION BY stage) n
      FROM (SELECT '1.접수' AS stage, accept_ms AS v FROM measure.stages
            UNION ALL SELECT '2.체결 대기', wait_ms FROM measure.stages
            UNION ALL SELECT '3.알림', notify_ms FROM measure.stages
            UNION ALL SELECT '4.전체', fill_recv_ms - sent_ms FROM measure.stages) u) x
GROUP BY stage ORDER BY stage;

-- 보낸 시각 10초 구간별 평균: 어느 단계가 시간이 지나며 늘어나는가(밀림)
SELECT '2. 10초 구간별 평균 ms' AS section, FLOOR((s.sent_ms - r.start_ms) / 10000) * 10 AS from_s, COUNT(*) AS n,
       ROUND(AVG(accept_ms)) AS accept, ROUND(AVG(wait_ms)) AS wait, ROUND(AVG(notify_ms)) AS notify
FROM measure.stages s JOIN measure.k6_runs r ON r.run = @run
GROUP BY from_s ORDER BY from_s;

SELECT '3. 종목별 평균 ms' AS section, symbol_code, COUNT(*) AS n,
       ROUND(AVG(accept_ms)) AS accept, ROUND(AVG(wait_ms)) AS wait, ROUND(AVG(notify_ms)) AS notify
FROM measure.stages GROUP BY symbol_code ORDER BY symbol_code;

-- 음수가 많으면 시계 차이 보정이 틀린 것이다
SELECT '4. 음수 구간(시계 점검)' AS section, SUM(accept_ms < 0) AS accept_negative, SUM(wait_ms < 0) AS wait_negative, SUM(notify_ms < 0) AS notify_negative,
       MIN(accept_ms) AS min_accept, MIN(notify_ms) AS min_notify
FROM measure.stages;
