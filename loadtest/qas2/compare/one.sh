#!/bin/bash
# QAS 2 비교 측정 한 회차(ADR 0017). 로컬 PC에서 실행하고 SSM으로 각 인스턴스에 단계를 보낸다.
#   loadtest/qas2/compare/one.sh <run> <배치 최대 크기>        예: one.sh c-b1-r1 1
# 앞 조건: 앱 EC2·생성기·RDS·수집용 EC2가 켜져 있고(deploy/monitoring-up.sh), 앱 EC2와 생성기의 /opt/m에 저장소의
#   loadtest, scripts/seed가 있다. 상태 파일 ST(기본 ~/stock-single-was-aws.env).
# 단계(출력은 WORK/<run>/<단계>.txt):
#   1-prep  [앱]   배치 크기 설정, DB 초기화(측정용 seed + 사전 매도 종목당 9,000), 앱 재시작(기동 복구)
#   2-warm  [생성기] JIT 예열 300건/초 150초
#   3-drain [앱]   처리 완료(RECEIVED 0) 대기, 예열 주문의 구간 기록 비우기
#   4-diag  [앱]   진단 기록(CPU·스레드·지표, JFR 없음)
#   5-run   [생성기] SSE 수집기 + k6 QAS 2(15+60초), k6 결과는 Prometheus로
#   6-ana   [생성기] 판정 분석(RDS 3306은 이 단계 동안만 연다)
#   7-post  [앱]   처리 완료 대기, 구간 기록 내보내기·적재, 구간 통계·워터폴, 잔고 정확성, 모니터링 몫
#   8-mon   [수집용] E2E를 E2E 전용 Prometheus에 넣기, 시스템 지표 CSV
# 이 PC가 잠들면 다음 단계를 보내지 못해 멈춘다(원격 측정은 영향 없음). 측정하는 동안 PC를 켜 둔다.
set -u
RUN=$1; BATCH=$2
C=$(cd "$(dirname "$0")" && pwd)
WORK=${WORK:-$C/work}; D=$WORK/$RUN; mkdir -p "$D"
ST=${ST:-$HOME/stock-single-was-aws.env}
. "$ST"; . "$C/../../../deploy/aws-lib.sh"
sub() { sed "s/__APP__/$APP_PRIVATE_IP/g; s/__MON__/$MON_PRIVATE_IP/g; s/__DB__/$DB_HOST/g" "$1"; }
step() {
  local n=$1 f=$2 t=$3
  echo "== $RUN $n $(date -u +%T)"
  ssm_run "$f" "$t" 900 > "$D/$n.txt" 2>&1; local r=$?
  grep -vE "^\s*$|WARNING! Your|credential" "$D/$n.txt" | tail -"${4:-6}"
  return $r
}

{ echo "BATCH=$BATCH"; cat "$C/prep.tmpl"; } > "$D/prep.sh";          step 1-prep "$D/prep.sh" "$INSTANCE" 4 || exit 1
sub "$C/warm.tmpl" > "$D/warm.sh";                                      step 2-warm "$D/warm.sh" "$LOADGEN" 4 || exit 1
step 3-drain "$C/drain.sh" "$INSTANCE" 2 || exit 1
printf 'OUT=/opt/m/%s/app DURATION=110 PROFILE_S=0 /opt/m/loadtest/tools/app-diag.sh\n' "$RUN" > "$D/diag.sh"
step 4-diag "$D/diag.sh" "$INSTANCE" 1 || exit 1
{ echo "RUN=$RUN"; sub "$C/run.tmpl"; } > "$D/run.sh";                 step 5-run "$D/run.sh" "$LOADGEN" 20 || exit 1
aws ec2 authorize-security-group-ingress --group-id "$RDS_SG" --ip-permissions \
  "IpProtocol=tcp,FromPort=3306,ToPort=3306,UserIdGroupPairs=[{GroupId=$LOADGEN_SG,Description=measure-analysis}]" >/dev/null 2>&1
{ echo "RUN=$RUN"; sub "$C/ana.tmpl"; } > "$D/ana.sh";                 step 6-ana "$D/ana.sh" "$LOADGEN" 25
aws ec2 revoke-security-group-ingress --group-id "$RDS_SG" --ip-permissions \
  "IpProtocol=tcp,FromPort=3306,ToPort=3306,UserIdGroupPairs=[{GroupId=$LOADGEN_SG}]" >/dev/null 2>&1
echo "3306 closed $(date -u +%T)"
{ echo "RUN=$RUN BATCH=$BATCH"; cat "$C/post.tmpl"; } > "$D/post.sh";  step 7-post "$D/post.sh" "$INSTANCE" 80
K=$(awk '/^K6START/{print $2}' "$D/5-run.txt"); FROM=$((K / 1000 - 60)); TO=$((K / 1000 + 75 + 150))
{ echo "RUN=$RUN BATCH=$BATCH FROM=$FROM TO=$TO"; cat "$C/mon.tmpl"; } > "$D/mon.sh"; step 8-mon "$D/mon.sh" "$MON" 5
echo "== $RUN done $(date -u +%T)"
