#!/bin/bash
# 수집용 EC2와 측정 수집 스택을 만든다(ADR 0017). 앱 EC2, 부하 생성기, RDS가 켜져 있어야 한다.
#   deploy/monitoring-up.sh            (상태 파일: ST=~/stock-single-was-aws.env)
# 하는 일
#   1. 보안 그룹 stock-single-was-monitoring: Grafana 3000은 내 IP만, Prometheus 9090은 생성기만(k6 결과 전송)
#      앱 EC2 SG에 8081(관리 포트)·9100, 생성기 SG에 9100, RDS SG에 3306을 수집용 SG에서만 연다
#   2. Grafana 관리자 비밀번호를 Parameter Store(SecureString)에 두고 EC2 역할이 그것만 읽게 한다
#   3. 수집용 EC2(m7i.large, 같은 서브넷·AZ, 태그 Project)를 만들고 deploy/monitoring을 보낸다
#   4. RDS에 조회 전용 계정 exporter를 만들고(비밀번호는 매번 새로, 수집용 EC2 파일에만) 수집 스택을 띄운다
#   5. 앱 EC2와 생성기에 node_exporter를 띄운다
# 다시 실행해도 된다(있는 것은 그대로 쓴다). 지우기: deploy/monitoring-down.sh
set -euo pipefail
ST=${ST:-$HOME/stock-single-was-aws.env}
. "$ST"
here=$(cd "$(dirname "$0")" && pwd)
. "$here/aws-lib.sh"
MON_TYPE=${MON_TYPE:-m7i.large}
: "${ACCOUNT:?}" "${VPC:?}" "${SUBNET:?}" "${INSTANCE:?}" "${LOADGEN:?}" "${EC2_SG:?}" "${RDS_SG:?}" "${LOADGEN_SG:?}"
: "${DB_HOST:?}" "${APP_PRIVATE_IP:?}" "${LOADGEN_PRIVATE_IP:?}"
TAG='{Key=Project,Value=stock-single-was}'

echo "== 0. 앞 자원 상태"
for i in "$INSTANCE" "$LOADGEN"; do
  s=$(aws ec2 describe-instances --instance-ids "$i" --query 'Reservations[0].Instances[0].State.Name' --output text)
  [ "$s" = running ] || { echo "$i is $s. 먼저 켠다"; exit 1; }
done
s=$(aws rds describe-db-instances --db-instance-identifier stock-single-was --query 'DBInstances[0].DBInstanceStatus' --output text)
[ "$s" = available ] || { echo "RDS is $s. 먼저 켠다"; exit 1; }

echo "== 1. 보안 그룹"
MY_IP=$(curl -s https://checkip.amazonaws.com); state_set "$ST" MY_IP "$MY_IP"
MON_SG=${MON_SG:-}
if [ -z "$MON_SG" ]; then
  MON_SG=$(aws ec2 create-security-group --group-name stock-single-was-monitoring \
    --description "stock-single-was measurement collector (Prometheus, Grafana)" --vpc-id "$VPC" \
    --tag-specifications "ResourceType=security-group,Tags=[$TAG]" --query GroupId --output text)
  state_set "$ST" MON_SG "$MON_SG"
fi
sg_allow_cidr "$MON_SG" 3000 "$MY_IP/32" grafana-my-ip
sg_allow_group "$MON_SG" 9090 "$LOADGEN_SG" k6-remote-write
sg_allow_group "$EC2_SG" 8081 "$MON_SG" prometheus-app-metrics
sg_allow_group "$EC2_SG" 9100 "$MON_SG" prometheus-node
sg_allow_group "$LOADGEN_SG" 9100 "$MON_SG" prometheus-node
sg_allow_group "$RDS_SG" 3306 "$MON_SG" mysqld-exporter
echo "MON_SG=$MON_SG (Grafana는 $MY_IP 에서만)"

echo "== 2. Grafana 관리자 비밀번호"
if ! aws ssm get-parameter --name /stock-single-was/grafana-admin-password >/dev/null 2>&1; then
  aws ssm put-parameter --name /stock-single-was/grafana-admin-password --type SecureString \
    --value "$(openssl rand -base64 36 | tr -dc 'A-Za-z0-9' | head -c 20)" --tags Key=Project,Value=stock-single-was >/dev/null
fi
aws iam put-role-policy --role-name stock-single-was-ec2 --policy-name read-grafana-password --policy-document \
  "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\",\"Action\":\"ssm:GetParameter\",\"Resource\":\"arn:aws:ssm:$AWS_REGION:$ACCOUNT:parameter/stock-single-was/grafana-admin-password\"}]}"

echo "== 3. 수집용 EC2"
MON=${MON:-}
state=$([ -n "$MON" ] && aws ec2 describe-instances --instance-ids "$MON" --query 'Reservations[0].Instances[0].State.Name' --output text 2>/dev/null || echo none)
if [ "$state" = none ] || [ "$state" = terminated ] || [ "$state" = shutting-down ]; then
  AMI=$(aws ssm get-parameter --name /aws/service/ami-amazon-linux-latest/al2023-ami-kernel-default-x86_64 --query Parameter.Value --output text)
  ud=$(mktemp)
  cat > "$ud" <<'EOF'
#!/bin/bash
dnf install -y docker
systemctl enable --now docker
mkdir -p /usr/local/lib/docker/cli-plugins
curl -sSL https://github.com/docker/compose/releases/latest/download/docker-compose-linux-x86_64 \
  -o /usr/local/lib/docker/cli-plugins/docker-compose
chmod +x /usr/local/lib/docker/cli-plugins/docker-compose
EOF
  MON=$(aws ec2 run-instances --image-id "$AMI" --instance-type "$MON_TYPE" --subnet-id "$SUBNET" \
    --iam-instance-profile Name=stock-single-was-ec2 --security-group-ids "$MON_SG" \
    --block-device-mappings 'DeviceName=/dev/xvda,Ebs={VolumeSize=20,VolumeType=gp3}' \
    --metadata-options HttpTokens=required --user-data "file://$(aws_path "$ud")" \
    --tag-specifications "ResourceType=instance,Tags=[{Key=Name,Value=stock-single-was-monitoring},$TAG]" \
      "ResourceType=volume,Tags=[$TAG]" \
    --query 'Instances[0].InstanceId' --output text)
  rm -f "$ud"
  state_set "$ST" MON "$MON"
elif [ "$state" = stopped ]; then
  aws ec2 start-instances --instance-ids "$MON" >/dev/null
fi
aws ec2 wait instance-status-ok --instance-ids "$MON"
MON_PRIVATE_IP=$(aws ec2 describe-instances --instance-ids "$MON" --query 'Reservations[0].Instances[0].PrivateIpAddress' --output text)
MON_PUBLIC_IP=$(aws ec2 describe-instances --instance-ids "$MON" --query 'Reservations[0].Instances[0].PublicIpAddress' --output text)
state_set "$ST" MON_PRIVATE_IP "$MON_PRIVATE_IP"; state_set "$ST" MON_PUBLIC_IP "$MON_PUBLIC_IP"
for i in $(seq 1 60); do
  [ "$(aws ssm describe-instance-information --filters "Key=InstanceIds,Values=$MON" \
    --query 'InstanceInformationList[0].PingStatus' --output text)" = Online ] && break; sleep 5
done
tmp=$(mktemp -d)
printf 'for i in $(seq 1 60); do docker compose version >/dev/null 2>&1 && break; sleep 5; done; docker compose version\n' > "$tmp/wait.sh"
ssm_first "$tmp/wait.sh" "$MON"
echo "MON=$MON private=$MON_PRIVATE_IP public=$MON_PUBLIC_IP"

echo "== 4. 수집 스택 보내고 띄우기"
tar -C "$here/monitoring" --exclude=./prometheus.yml --exclude=./mysqld-exporter.cnf --exclude=./.env \
  --exclude=./backfill --exclude=./analysis -czf "$tmp/mon.tgz" .
tar -C "$here/../loadtest" -czf "$tmp/analysis.tgz" analysis/classify.sql analysis/schema.sql
ssm_put "$tmp/mon.tgz" "$MON" /opt/mon/mon.tgz
ssm_put "$tmp/analysis.tgz" "$MON" /opt/mon/analysis.tgz
cat > "$tmp/up.sh" <<EOF
set -e; cd /opt/mon; umask 022
tar -xzf mon.tgz && tar -xzf analysis.tgz && rm -f mon.tgz analysis.tgz
P="aws ssm get-parameter --region $AWS_REGION --with-decryption --query Parameter.Value --output text --name"
DBPW=\$(\$P /stock-single-was/db-password)
GFPW=\$(\$P /stock-single-was/grafana-admin-password)
EXPW=\$(openssl rand -hex 16)
docker pull -q mysql:8.4 >/dev/null
# mysqld_exporter용 조회 전용 계정. 띄울 때마다 비밀번호를 새로 만들고 이 인스턴스 파일에만 둔다
docker run -i --rm -e MYSQL_PWD="\$DBPW" mysql:8.4 mysql -h $DB_HOST -ussw <<SQL
CREATE USER IF NOT EXISTS 'exporter'@'%' IDENTIFIED BY '\$EXPW' WITH MAX_USER_CONNECTIONS 3;
ALTER USER 'exporter'@'%' IDENTIFIED BY '\$EXPW' WITH MAX_USER_CONNECTIONS 3;
GRANT PROCESS, REPLICATION CLIENT ON *.* TO 'exporter'@'%';
GRANT SELECT ON performance_schema.* TO 'exporter'@'%';
SQL
printf '[client]\nhost=%s\nport=3306\nuser=exporter\npassword=%s\n' $DB_HOST "\$EXPW" > mysqld-exporter.cnf
chown 65534:65534 mysqld-exporter.cnf; chmod 600 mysqld-exporter.cnf   # 컨테이너 사용자(nobody)만 읽는다
sed -e 's/\\\${APP_HOST}/$APP_PRIVATE_IP/g; s/\\\${APP_MGMT_PORT}/8081/g; s/\\\${GEN_HOST}/$LOADGEN_PRIVATE_IP/g' prometheus.yml.tmpl > prometheus.yml
printf 'GRAFANA_ADMIN_PASSWORD=%s\n' "\$GFPW" > .env; chmod 600 .env
# 측정 뒤 E2E 넣기(e2e-backfill.sh)가 쓰는 DB 클라이언트. 비밀번호는 실행할 때 Parameter Store에서 읽는다
cat > mysql.sh <<'SH'
#!/bin/bash
exec docker run -i --rm -e MYSQL_PWD="\$(aws ssm get-parameter --region $AWS_REGION --with-decryption --query Parameter.Value --output text --name /stock-single-was/db-password)" mysql:8.4 mysql -h $DB_HOST -ussw "\$@"
SH
chmod 700 mysql.sh e2e-backfill.sh
docker compose up -d 2>&1 | tail -4
# 설정(데이터소스·대시보드)이 바뀌었을 수 있으니 Grafana는 다시 만든다. 수집 저장소(prometheus)는 그대로 둔다
docker compose up -d --force-recreate --no-deps grafana 2>&1 | tail -1
EOF
ssm_run "$tmp/up.sh" "$MON" 900

echo "== 5. node_exporter(앱 EC2, 생성기)"
cat > "$tmp/ne.sh" <<'EOF'
docker rm -f node-exporter >/dev/null 2>&1 || true
docker run -d --restart unless-stopped --name node-exporter --net host --pid host -v /:/host:ro,rslave \
  prom/node-exporter:v1.9.1 --path.rootfs=/host >/dev/null && echo "node-exporter up on $(hostname)"
EOF
ssm_first "$tmp/ne.sh" "$INSTANCE"
ssm_first "$tmp/ne.sh" "$LOADGEN"

echo "== 6. 수집 대상 확인"
cat > "$tmp/check.sh" <<'EOF'
sleep 15
curl -s localhost:9090/api/v1/targets | grep -o '"scrapeUrl":"[^"]*"\|"health":"[a-z]*"' | paste - - | sed 's/"scrapeUrl"://; s/"health"://'
EOF
ssm_run "$tmp/check.sh" "$MON"
rm -rf "$tmp"

cat <<EOF

Grafana   http://$MON_PUBLIC_IP:3000   (익명은 읽기 전용. 관리자 admin, 비밀번호:
          aws ssm get-parameter --name /stock-single-was/grafana-admin-password --with-decryption --query Parameter.Value --output text)
k6 결과   -o experimental-prometheus-rw, K6_PROMETHEUS_RW_SERVER_URL=http://$MON_PRIVATE_IP:9090/api/v1/write
E2E 넣기  수집용 EC2에서: cd /opt/mon && MYSQL=./mysql.sh RUN=<run> BATCH=<1|100> ./e2e-backfill.sh
EOF
