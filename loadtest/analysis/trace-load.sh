#!/bin/bash
# 앱이 내보낸 주문별 구간 기록(POST /actuator/ordertrace, ADR 0017)을 measure.order_trace에 넣는다(묶음 INSERT).
#   MYSQL="mysql -h HOST -u USER" loadtest/analysis/trace-load.sh <run> <order-trace.csv>
# CSV: order_id,account_id,client_order_id,symbol,batch_size,stage,start_us,end_us,net_us
# 같은 run을 다시 넣으면 먼저 지운다. 측정의 부하·관찰이 끝난 뒤에만 실행한다.
set -euo pipefail
RUN=$1; CSV=$2
: "${MYSQL:?MYSQL command is required}"
BATCH=2000

$MYSQL <<'SQL'
CREATE DATABASE IF NOT EXISTS measure DEFAULT CHARACTER SET utf8mb4;
-- 주문 하나의 구간 한 줄. 시작·끝은 앱 EC2 시계(epoch μs)이고 A0 시작만 클라이언트 시계다.
-- net_us = 끝 − 시작 − 안의 커넥션 대기(A1·C0). A1·C0은 주문 하나에 여러 줄일 수 있다
CREATE TABLE IF NOT EXISTS measure.order_trace (
  run             VARCHAR(40)  NOT NULL,
  order_id        BIGINT       NOT NULL,
  client_order_id VARCHAR(100) NOT NULL,
  batch_size      INT          NOT NULL,
  stage           VARCHAR(4)   NOT NULL,
  start_us        BIGINT       NOT NULL,
  end_us          BIGINT       NOT NULL,
  net_us          BIGINT       NOT NULL,
  KEY ix_order_trace (run, order_id),
  KEY ix_order_trace_stage (run, stage)
);
SQL

{
  echo "DELETE FROM measure.order_trace WHERE run='$RUN';"
  awk -F, -v run="$RUN" -v b=$BATCH 'NR>1{
      if (n % b == 0) { if (n) print ";"; printf "INSERT INTO measure.order_trace VALUES" } else printf ","
      printf "(\x27%s\x27,%s,\x27%s\x27,%s,\x27%s\x27,%s,%s,%s)", run, $1, $3, $5, $6, $7, $8, $9
      n++ } END { if (n) print ";" }' "$CSV"
} | $MYSQL

$MYSQL -N -e "SELECT 'order_trace rows', COUNT(*), 'orders', COUNT(DISTINCT order_id) FROM measure.order_trace WHERE run='$RUN'" < /dev/null
