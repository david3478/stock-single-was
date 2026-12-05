#!/bin/bash
# collect.sh <결과 폴더>: one.sh가 남긴 WORK/c-b*-r* 회차 출력을 CSV로 모은다(ADR 0017 9절).
#   runs.csv        회차별 판정과 유효 조건(생성기 CPU, 수집기, 구간 기록 상한, 잔고 정확성, 모니터링 몫)
#   stage-stats.csv 회차·구간별 count, 평균, p50, p95, p99, max(ms)
#   metrics-<run>.csv 시스템 지표(5초)
#   official.csv    버전마다 E2E p99가 3회 중 가운데인 회차
#   waterfall.csv   공식 회차의 E2E p50·p99 주문의 구간별 시각
set -u
C=$(cd "$(dirname "$0")" && pwd); W=${WORK:-$C/work}
OUT=$1; mkdir -p "$OUT"
runs=$(ls -d $W/c-b*-r* | xargs -n1 basename | sort -t- -k2,2 -k3,3)

echo "run,batch,k6_reqs_per_s,orders_sent,judged,cls_A,cls_B,cls_C,cls_D,cls_E,within_300ms,within_300ms_pct,e2e_p50_ms,e2e_p95_ms,e2e_p99_ms,e2e_max_ms,dropped_iterations,vus_max,gen_cpu_max,gen_cpu_secs_ge_80,collector_errors,collector_max_queue,trace_dropped,balance_all_zero,mon_node_exporter_pct_core,mon_mgmt_threads_pct_core,app_cpu_avg_busy,app_cpu_max,valid" > $OUT/runs.csv
echo "run,batch,stage,count,avg_ms,p50_ms,p95_ms,p99_ms,max_ms" > $OUT/stage-stats.csv
for r in $runs; do
  d=$W/$r; b=$(echo $r | sed 's/c-b\([0-9]*\)-.*/\1/')
  [ -f $d/7-post.txt ] || continue
  rps=$(awk '/http_reqs/{print $3; exit}' $d/5-run.txt | sed 's/\/s//')
  sent=$(awk '/ORD lines/{print $3}' $d/5-run.txt)
  drop=$(awk '/dropped_iterations/{print $2; exit}' $d/5-run.txt)
  vus=$(awk '/vus_max/{print $2; exit}' $d/5-run.txt)
  gmax=$(sed -n 's/.*max=\([0-9.]*\) secs>=80:\([0-9]*\).*/\1/p' $d/5-run.txt); g80=$(sed -n 's/.*secs>=80:\([0-9]*\).*/\1/p' $d/5-run.txt)
  cerr=$(awk '/collector errors/{print $3}' $d/5-run.txt)
  cq=$(sed -n 's/^collector max queue \([0-9][0-9]*\) .*/\1/p' $d/5-run.txt); cq=${cq:-0}
  judged=$(awk -F'\t' '/^1. 주문 수/{print $2}' $d/6-ana.txt)
  cls() { awk -F'\t' -v c=$1 '/^2. 분류/ && $2==c{print $3}' $d/6-ana.txt; }
  w=$(awk -F'\t' '/^3. 판정/{print $2","$4}' $d/6-ana.txt)
  e2e=$(awk -F'\t' '/^4. 성공/{print $3","$4","$5","$6}' $d/6-ana.txt)
  td=$(awk '/order_trace_dropped_total/{print $NF}' $d/7-post.txt)
  bal=$(awk '/^BALANCE/{getline; getline; s=0; for(i=1;i<=NF;i++) s+=($i!=0); print (s==0?"yes":"NO")}' $d/7-post.txt)
  ne=$(sed -n 's/.*node_exporter avg=\([0-9.]*\)%.*/\1/p' $d/7-post.txt); mg=$(sed -n 's/mgmt port threads avg=\([0-9.]*\)%.*/\1/p' $d/7-post.txt)
  ac=$(sed -n 's/app host CPU(busy secs) n=[0-9]* avg=\([0-9.]*\) max=\([0-9.]*\).*/\1,\2/p' $d/7-post.txt)
  valid=$([ "${g80:-1}" = 0 ] && [ "${cerr:-1}" = 0 ] && [ "${td:-1}" = 0.0 ] && [ "$bal" = yes ] && echo yes || echo CHECK)
  echo "$r,$b,$rps,$sent,$judged,$(cls A),$(cls B),$(cls C),$(cls D),$(cls E),$w,$e2e,$drop,$vus,$gmax,$g80,$cerr,$cq,$td,$bal,$ne,$mg,$ac,$valid" >> $OUT/runs.csv
  awk -F'\t' -v OFS=, '/^STAGE/{print $2,$3,$4,$5,$6,$7,$8,$9,$10}' $d/7-post.txt >> $OUT/stage-stats.csv
  awk '/^ts_s/{p=1} p && /^(ts_s|17)/' $d/8-mon.txt > $OUT/metrics-$r.csv
done

# 공식 회차: 버전마다 E2E p99(성공 주문)가 가운데인 회차(ADR 0017 6절)
echo "version,official_run,e2e_p99_ms_of_3_runs" > $OUT/official.csv
for b in 1 100; do
  rows=$(awk -F, -v b=$b 'NR>1 && $2==b{print $15","$1}' $OUT/runs.csv | sort -t, -k1,1n)
  n=$(echo "$rows" | grep -c .); [ "$n" -ge 1 ] || continue
  mid=$(echo "$rows" | sed -n "$(( (n + 1) / 2 ))p" | cut -d, -f2)
  echo "batch$b,$mid,$(echo "$rows" | cut -d, -f1 | paste -sd'/')" >> $OUT/official.csv
done

echo "version,run,pick,order_id,e2e_ms,stage,start_us,end_us,net_us,offset_ms_from_sent" > $OUT/waterfall.csv
tail -n +2 $OUT/official.csv | while IFS=, read v r _; do
  awk -F'\t' -v OFS=, -v v=$v '/^WATERFALL/{k=$4; if($7=="SENT") s[k]=$8; rows[++n]=$0} END{for(i=1;i<=n;i++){split(rows[i],f,"\t"); print v,f[2],f[4],f[5],f[6],f[7],f[8],f[9],f[10],(f[8]-s[f[4]])/1000}}' $W/$r/7-post.txt >> $OUT/waterfall.csv
done
ls -l $OUT | awk 'NR>1{print $5, $9}'
