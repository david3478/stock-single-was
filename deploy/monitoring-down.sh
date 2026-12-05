#!/bin/bash
# monitoring-up.sh로 만든 것을 지운다: 수집용 EC2(데이터 포함), 보안 그룹과 규칙, node_exporter, RDS exporter 계정.
#   deploy/monitoring-down.sh          (상태 파일: ST=~/stock-single-was-aws.env)
# Grafana 비밀번호 파라미터와 EC2 역할의 읽기 정책은 남긴다(다시 만들 때 쓴다).
# Prometheus 데이터는 인스턴스와 함께 지워진다. 남길 결과는 지우기 전에 CSV로 내보낸다.
set -euo pipefail
ST=${ST:-$HOME/stock-single-was-aws.env}
. "$ST"
here=$(cd "$(dirname "$0")" && pwd)
. "$here/aws-lib.sh"
tmp=$(mktemp -d)

running() { [ -n "${1:-}" ] && [ "$(aws ec2 describe-instances --instance-ids "$1" \
  --query 'Reservations[0].Instances[0].State.Name' --output text 2>/dev/null)" = running ]; }

echo "== node_exporter 정리, RDS exporter 계정 삭제"
printf 'docker rm -f node-exporter >/dev/null 2>&1; echo "node-exporter removed on $(hostname)"\n' > "$tmp/ne.sh"
for i in "${INSTANCE:-}" "${LOADGEN:-}"; do
  if running "$i"; then ssm_run "$tmp/ne.sh" "$i" | head -1; else echo "skip $i (not running)"; fi
done
if running "${INSTANCE:-}"; then
  cat > "$tmp/drop.sh" <<EOF
docker run -i --rm -e MYSQL_PWD="\$(aws ssm get-parameter --region $AWS_REGION --with-decryption --query Parameter.Value --output text --name /stock-single-was/db-password)" \
  mysql:8.4 mysql -h $DB_HOST -ussw -e "DROP USER IF EXISTS 'exporter'@'%'" && echo "exporter user dropped"
EOF
  ssm_run "$tmp/drop.sh" "$INSTANCE" | head -1
else
  echo "앱 EC2가 꺼져 있어 RDS의 exporter 계정은 남는다(조회 전용, 다음 up에서 비밀번호를 바꾼다)"
fi

echo "== 수집용 EC2 종료"
if [ -n "${MON:-}" ]; then
  aws ec2 terminate-instances --instance-ids "$MON" >/dev/null || true
  aws ec2 wait instance-terminated --instance-ids "$MON" || true
  echo "terminated $MON"
fi

echo "== 보안 그룹 규칙과 그룹"
if [ -n "${MON_SG:-}" ]; then
  sg_revoke_group "$EC2_SG" 8081 "$MON_SG"
  sg_revoke_group "$EC2_SG" 9100 "$MON_SG"
  sg_revoke_group "$LOADGEN_SG" 9100 "$MON_SG"
  sg_revoke_group "$RDS_SG" 3306 "$MON_SG"
  aws ec2 delete-security-group --group-id "$MON_SG" && echo "deleted $MON_SG"
fi

for k in MON MON_SG MON_PRIVATE_IP MON_PUBLIC_IP; do state_unset "$ST" "$k"; done
rm -rf "$tmp"
echo "done"
