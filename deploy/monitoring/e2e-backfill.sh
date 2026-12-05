#!/bin/bash
# 측정 뒤 E2E(k6 보낸 시각 → 수집기가 체결 알림을 받은 시각)를 1초 단위로 계산해 Prometheus에 원래 시각으로 넣는다(ADR 0017).
# 측정 분석(load.sh로 적재)이 끝난 run에 대해 수집 스택이 있는 곳에서 실행한다.
#   MYSQL="mysql -h HOST -u USER" RUN=<run> BATCH=<배치 최대 크기> deploy/monitoring/e2e-backfill.sh
# 값은 바꾸지 않는다: 같은 분류(classify.sql)로 실패까지 포함해 계산하고, 결과 파일(backfill/e2e-<run>.om)을 남긴다.
set -euo pipefail
: "${MYSQL:?MYSQL command is required}"
: "${RUN:?RUN is required}"
: "${BATCH:?BATCH is required}"
here=$(cd "$(dirname "$0")" && pwd)
# 저장소에서는 loadtest/analysis, 수집용 EC2에서는 같은 폴더의 analysis/
ANALYSIS_DIR=${ANALYSIS_DIR:-$([ -d "$here/analysis" ] && echo "$here/analysis" || echo "$here/../../loadtest/analysis")}
mkdir -p "$here/backfill"
out="$here/backfill/e2e-$RUN.om"

{ echo "SET @run = '$RUN';"; cat "$ANALYSIS_DIR/classify.sql"; } | $MYSQL --default-character-set=utf8mb4 -N -B >/dev/null
{ echo "SET @run = '$RUN', @batch = '$BATCH';"; cat "$here/e2e.sql"; } | $MYSQL --default-character-set=utf8mb4 -N -B -r > "$out"
echo "seconds: $(grep -c '^qas2_e2e_p99_seconds' "$out")  file: $out"

# promtool은 Prometheus 이미지에 있다. 블록을 데이터 폴더에 바로 만든다(겹치는 블록은 Prometheus가 합친다).
# 수집 스택 폴더에서 compose를 부른다(compose.yml을 이 폴더에서 찾는다).
# MSYS_NO_PATHCONV: Windows Git Bash에서 컨테이너 안 경로(/backfill)를 바꾸지 않게 한다(리눅스에서는 영향 없음)
cd "$here"
MSYS_NO_PATHCONV=1 docker compose exec -T prometheus \
  promtool tsdb create-blocks-from openmetrics "/backfill/$(basename "$out")" /prometheus | tail -3
# 새 블록은 Prometheus가 블록을 다시 읽을 때 보인다. 재시작으로 바로 읽힌다(데이터는 볼륨에 남는다)
docker compose restart prometheus >/dev/null
echo "prometheus restarted; query: qas2_e2e_p99_seconds{run=\"$RUN\"}"
