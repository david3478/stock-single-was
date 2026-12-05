-- 주문별 구간 기록으로 회차 결과를 만든다(ADR 0017). 입력: @run, @batch(배치 최대 크기 라벨).
-- 먼저 classify.sql을 같은 @run으로 실행해 measure.orders_cls(판정 대상, 분류, E2E)를 만들고, trace-load.sh로 기록을 넣어 둔다.
-- 구간 값은 주문 하나 기준(배치면 그 배치의 값을 받는다)이고, A1·C0은 주문 안의 합계다. 판정 대상(예열 제외) 주문만 쓴다.
-- 백분위는 최근접 순위(정렬한 n개 중 CEIL(n × p)번째).

-- 1. 구간 통계(ms). E2E는 체결 알림을 받은 주문(A)만, 실패 수는 qas2.sql 판정에 있다
WITH j AS (
    SELECT order_id, latency_ms FROM measure.orders_cls WHERE judged AND order_id IS NOT NULL
), per_order AS (
    SELECT t.stage, t.order_id, SUM(t.net_us) / 1000 AS v
    FROM measure.order_trace t JOIN j ON j.order_id = t.order_id
    WHERE t.run = @run
    GROUP BY t.stage, t.order_id
    UNION ALL
    SELECT 'E2E', order_id, latency_ms FROM measure.orders_cls WHERE judged AND cls = 'A'
), r AS (
    SELECT stage, v, ROW_NUMBER() OVER (PARTITION BY stage ORDER BY v) AS rn, COUNT(*) OVER (PARTITION BY stage) AS n
    FROM per_order
)
SELECT 'STAGE' AS section, @run AS run, @batch AS batch, stage, MAX(n) AS count,
       ROUND(AVG(v), 3) AS avg_ms,
       ROUND(MAX(CASE WHEN rn = CEIL(n * 0.50) THEN v END), 3) AS p50_ms,
       ROUND(MAX(CASE WHEN rn = CEIL(n * 0.95) THEN v END), 3) AS p95_ms,
       ROUND(MAX(CASE WHEN rn = CEIL(n * 0.99) THEN v END), 3) AS p99_ms,
       ROUND(MAX(v), 3) AS max_ms
FROM r
GROUP BY stage
ORDER BY FIELD(stage, 'A0', 'A1', 'A2', 'A3', 'A4', 'A5', 'A6', 'B', 'C0', 'C1', 'C2A', 'C2B', 'C2C', 'D1', 'D2', 'D3', 'E2E');

-- 2. 워터폴용 주문: E2E(체결 알림을 받은 주문)가 p50, p99에 가장 가까운 주문 하나씩. 그 주문의 구간 전부와
--    보낸 시각(SENT, k6 시계), 받은 시각(RECV, 생성기 시계)을 epoch μs로 낸다. 앱 EC2 시계와 생성기 시계의 차이는 chrony 기록으로 본다
WITH a AS (
    SELECT o.order_id, o.latency_ms, o.sent_ms, o.fill_recv_ms
    FROM measure.orders_cls o
    WHERE o.judged AND o.cls = 'A'
      AND EXISTS (SELECT 1 FROM measure.order_trace t WHERE t.run = @run AND t.order_id = o.order_id AND t.stage = 'D3')
), ranked AS (
    SELECT latency_ms, ROW_NUMBER() OVER (ORDER BY latency_ms) AS rn, COUNT(*) OVER () AS n FROM a
), target AS (
    SELECT 'p50' AS pick, MAX(CASE WHEN rn = CEIL(n * 0.50) THEN latency_ms END) AS ms FROM ranked
    UNION ALL
    SELECT 'p99', MAX(CASE WHEN rn = CEIL(n * 0.99) THEN latency_ms END) FROM ranked
), chosen AS (
    SELECT pick, (SELECT a.order_id FROM a ORDER BY ABS(a.latency_ms - target.ms), a.order_id LIMIT 1) AS order_id
    FROM target
)
SELECT 'WATERFALL' AS section, @run AS run, @batch AS batch, c.pick, c.order_id, a.latency_ms AS e2e_ms,
       x.stage, x.start_us, x.end_us, x.net_us
FROM chosen c
JOIN a ON a.order_id = c.order_id
JOIN (
    SELECT order_id, stage, start_us, end_us, net_us FROM measure.order_trace WHERE run = @run
    UNION ALL SELECT order_id, 'SENT', sent_ms * 1000, sent_ms * 1000, 0 FROM measure.orders_cls WHERE judged
    UNION ALL SELECT order_id, 'RECV', fill_recv_ms * 1000, fill_recv_ms * 1000, 0 FROM measure.orders_cls WHERE judged AND cls = 'A'
) x ON x.order_id = c.order_id
ORDER BY c.pick, x.start_us, x.stage;
