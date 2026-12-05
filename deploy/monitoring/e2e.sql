-- 측정 뒤 계산한 E2E를 1초 단위 지표로 만든다(ADR 0017). 결과는 OpenMetrics 텍스트이고 promtool로 Prometheus에 넣는다.
-- 입력: @run(측정 이름), @batch(라벨: 배치 최대 크기). measure.orders_cls가 이 run으로 만들어져 있어야 한다(classify.sql).
-- 시각은 주문을 보낸 시각(초)이다. 판정 대상(예열 제외)만 쓴다.
-- 실패(체결 알림을 못 받음: 분류 A가 아닌 모든 주문)는 300ms 초과로 세고, 백분위에서는 가장 느린 값(@cap_ms)으로 둔다.
--   mysql -N -B -r 로 실행한다(줄을 그대로 출력).
SET @cap_ms = 60000;

WITH j AS (
    SELECT FLOOR(sent_ms / 1000) AS sec, IF(cls = 'A', LEAST(latency_ms, @cap_ms), NULL) AS lat
    FROM measure.orders_cls
    WHERE judged
), r AS (
    SELECT sec, lat,
           ROW_NUMBER() OVER (PARTITION BY sec ORDER BY lat IS NULL, lat) AS rn,
           COUNT(*) OVER (PARTITION BY sec) AS n
    FROM j
), s AS (
    SELECT sec, MAX(n) AS n,
           SUM(lat IS NULL) AS failures,
           SUM(lat IS NULL OR lat > 300) AS over300,
           MAX(CASE WHEN rn = CEIL(n * 0.50) THEN COALESCE(lat, @cap_ms) END) AS p50,
           MAX(CASE WHEN rn = CEIL(n * 0.99) THEN COALESCE(lat, @cap_ms) END) AS p99
    FROM r
    GROUP BY sec
), om AS (
    SELECT 1 AS f, 0 AS body, 0 AS sec, '# TYPE qas2_e2e_p50_seconds gauge' AS line
    UNION ALL SELECT 1, 1, sec, CONCAT('qas2_e2e_p50_seconds{run="', @run, '",batch="', @batch, '"} ', p50 / 1000, ' ', sec) FROM s
    UNION ALL SELECT 2, 0, 0, '# TYPE qas2_e2e_p99_seconds gauge'
    UNION ALL SELECT 2, 1, sec, CONCAT('qas2_e2e_p99_seconds{run="', @run, '",batch="', @batch, '"} ', p99 / 1000, ' ', sec) FROM s
    UNION ALL SELECT 3, 0, 0, '# TYPE qas2_e2e_over300_ratio gauge'
    UNION ALL SELECT 3, 1, sec, CONCAT('qas2_e2e_over300_ratio{run="', @run, '",batch="', @batch, '"} ', over300 / n, ' ', sec) FROM s
    UNION ALL SELECT 4, 0, 0, '# TYPE qas2_e2e_orders gauge'
    UNION ALL SELECT 4, 1, sec, CONCAT('qas2_e2e_orders{run="', @run, '",batch="', @batch, '"} ', n, ' ', sec) FROM s
    UNION ALL SELECT 5, 0, 0, '# TYPE qas2_e2e_failures gauge'
    UNION ALL SELECT 5, 1, sec, CONCAT('qas2_e2e_failures{run="', @run, '",batch="', @batch, '"} ', failures, ' ', sec) FROM s
    UNION ALL SELECT 9, 0, 0, '# EOF'
)
SELECT line FROM om ORDER BY f, body, sec;
