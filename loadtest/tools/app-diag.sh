#!/bin/bash
# 앱 EC2 진단 기록(10단계 측정). 측정 시작 직전에 앱 EC2에서 root로 실행하고 바로 돌아온다(기록은 뒤에서 계속된다).
#   OUT=/opt/m/<run>/app DURATION=110 PROFILE_DELAY=20 PROFILE_S=25 loadtest/tools/app-diag.sh
# 기록(모두 1초 간격, DURATION초 동안):
#   sar.txt       장비 CPU: user / sys / softirq(%soft, 네트워크 처리) / iowait
#   pidstat.txt   프로세스별 CPU(Nginx, java, docker 등)
#   threads.txt   java 스레드별 CPU(스레드 이름: http-nio(요청 처리), symbol-worker, GC, C2 Compiler 등)
#   prom-1s.txt   앱 지표: 커넥션 풀 active/pending, 커넥션 획득 시간, T2 시간, 요청 처리 시간(uri별), GC
#   db-1s.txt     DB 연결 하나로 Threads_running(지금 실행 중인 쿼리 수), 행 잠금 대기, 커밋·쿼리 누계
#   ss-1s.txt     TCP 상태 요약(TIME_WAIT 수 등)
# JFR 녹화: PROFILE_DELAY초 뒤 PROFILE_S초 → diag.jfr (분석: jfr view hot-methods 등, JDK 컨테이너에서)
set -euo pipefail
: "${OUT:?OUT is required}"
DURATION=${DURATION:-110}; PROFILE_DELAY=${PROFILE_DELAY:-20}; PROFILE_S=${PROFILE_S:-25}
cd /opt/stock; . ./.env
mkdir -p "$OUT"; rm -f "$OUT"/*
APP=$(docker compose ps -q app)
JPID=$(docker inspect -f '{{.State.Pid}}' "$APP")
bg() { setsid nohup bash -c "$1" > /dev/null 2>&1 < /dev/null & }

bg "sar -u ALL 1 $DURATION > $OUT/sar.txt"
bg "pidstat -u 1 $DURATION > $OUT/pidstat.txt"
bg "pidstat -t -u -p $JPID 1 $DURATION > $OUT/threads.txt"
bg "for i in \$(seq 1 $DURATION); do echo \"\$(date +%s%3N) \$(ss -s | sed -n 2p)\"; sleep 1; done > $OUT/ss-1s.txt"

# 앱 지표: 컨테이너 안에서 1초마다(이미지에 curl이 없어 bash /dev/tcp)
docker exec -d "$APP" bash -c "for i in \$(seq 1 $DURATION); do t=\$(date +%s%3N); exec 3<>/dev/tcp/127.0.0.1/${MGMT_PORT:-8081}; printf 'GET /actuator/prometheus HTTP/1.0\r\n\r\n' >&3; grep -E '^(hikaricp_connections_(active|pending)|hikaricp_connections_acquire_seconds_(count|sum|max)|matching_confirm_seconds_(count|sum|max)|matching_batch_size_(count|sum|max)|http_server_requests_seconds_(count|sum|max)|jvm_gc_pause_seconds_(count|sum))' <&3 | sed \"s/^/\$t /\"; exec 3<&-; sleep 1; done > /tmp/prom-1s.txt 2>&1"

# DB 상태: 연결 하나로 1초마다(측정 부하에 거의 영향이 없다)
# 비밀번호는 환경 변수로만 넘긴다(프로세스 인자에 남기지 않는다)
export MYSQL_PWD=$(aws ssm get-parameter --region ap-northeast-2 --name /stock-single-was/db-password --with-decryption --query Parameter.Value --output text)
# performance_schema가 꺼져 있어도(RDS 기본) SHOW GLOBAL STATUS는 된다
{ for i in $(seq 1 "$DURATION"); do
    echo "SELECT CONCAT('T ', ROUND(UNIX_TIMESTAMP(NOW(3))*1000)); SHOW GLOBAL STATUS WHERE Variable_name IN ('Threads_running','Threads_connected','Questions','Com_commit','Innodb_row_lock_waits','Innodb_row_lock_time','Innodb_row_lock_current_waits'); DO SLEEP(1);"
  done; } > "$OUT/db-loop.sql"
bg "docker run -i --rm -e MYSQL_PWD mysql:8.4 mysql -h $DB_HOST -ussw -N < $OUT/db-loop.sql > $OUT/db-1s.txt 2>&1"

# JFR(JDK 내장 프로파일러): 예열 뒤 PROFILE_S초. 앱 이미지는 JRE라 jcmd가 없어서, JDK 컨테이너가 앱과 PID 공간을 공유해 붙는다.
# 붙는 데 쓰는 파일(/tmp/.java_pid1)이 양쪽에 보이도록 앱 컨테이너 파일 시스템(overlay2 merged)의 /tmp를 연결하고, 앱과 같은 uid:gid(999)로 실행한다.
# profile 설정: 10ms마다 실행 중인 메서드 표본(CPU를 쓴 코드), 소켓 읽기·스레드 대기(park)·락 대기 이벤트(DB 응답·커넥션 풀 대기)
# PROFILE_S=0이면 녹화하지 않는다(비교 측정: 프로파일러 부담을 빼고 잰다, ADR 0017)
if [ "$PROFILE_S" -gt 0 ]; then
  JCMD="docker run --rm --pid=container:$APP -v $(docker inspect -f "{{.GraphDriver.Data.MergedDir}}" $APP)/tmp:/tmp -u 999:999 eclipse-temurin:21-jdk jcmd 1"
  bg "sleep $PROFILE_DELAY; $JCMD JFR.start name=diag settings=profile duration=${PROFILE_S}s filename=/tmp/diag.jfr > $OUT/jfr-start.txt 2>&1;
      sleep $((PROFILE_S + 3)); docker cp $APP:/tmp/diag.jfr $OUT/diag.jfr"
fi
# 앱 지표 파일은 기록이 끝나면 꺼낸다
bg "sleep $((DURATION + 3)); docker cp $APP:/tmp/prom-1s.txt $OUT/prom-1s.txt"
echo "app-diag started $(date -u +%T) out=$OUT duration=${DURATION}s java_pid=$JPID"
