#!/bin/bash
# AWS 스크립트 공통 함수. 상태 파일(docs/DEPLOY.md의 $ST)을 불러온 뒤 source 한다.
#   . ~/stock-single-was-aws.env; . deploy/aws-lib.sh
# Windows Git Bash와 리눅스에서 모두 쓴다. 키 페어 없이 SSM으로만 인스턴스에 명령을 보낸다.
export MSYS_NO_PATHCONV=1 PYTHONUTF8=1 PYTHONIOENCODING=utf-8 AWS_PAGER=""
export AWS_REGION=${AWS_REGION:-ap-northeast-2}

# aws CLI에 넘길 로컬 파일 경로(Windows에서는 C:/... 형식)
aws_path() {
  if command -v cygpath >/dev/null 2>&1; then cygpath -m "$1"; else echo "$1"; fi
}

# ssm_run <스크립트 파일> <인스턴스> [제한 초]: 스크립트를 인스턴스에서 root로 실행하고 출력을 보여 준다.
# 매개변수를 파일(file://)로 넘긴다. 명령줄로 넘기면 Windows 명령줄 길이 제한(약 32KB)에 걸린다.
ssm_run() {
  local script=$1 target=$2 limit=${3:-600} pf id status
  pf=$(mktemp)
  printf '{"commands":["echo %s | base64 -d | bash"],"executionTimeout":["%s"]}' "$(base64 -w0 "$script")" "$limit" > "$pf"
  id=$(aws ssm send-command --instance-ids "$target" --document-name AWS-RunShellScript \
    --timeout-seconds 600 --parameters "file://$(aws_path "$pf")" --query Command.CommandId --output text) || { rm -f "$pf"; return 1; }
  rm -f "$pf"
  while :; do
    status=$(aws ssm get-command-invocation --command-id "$id" --instance-id "$target" --query Status --output text 2>/dev/null)
    case "$status" in Pending|InProgress|Delayed|"") sleep 3;; *) break;; esac
  done
  aws ssm get-command-invocation --command-id "$id" --instance-id "$target" \
    --query '[StandardOutputContent,StandardErrorContent]' --output text
  echo "[ssm $target: $status]"
  [ "$status" = Success ]
}

# ssm_put <로컬 파일> <인스턴스> <원격 경로>: 파일을 나눠 보내고 sha256으로 확인한다(SSM 매개변수 크기 제한).
ssm_put() {
  local src=$1 target=$2 dest=$3 tmp sum chunk part=0
  tmp=$(mktemp -d)
  sum=$(sha256sum "$src" | cut -d' ' -f1)
  base64 -w0 "$src" | fold -w 20000 > "$tmp/chunks"
  printf 'rm -f %s.b64\n' "$dest" > "$tmp/s.sh"
  ssm_run "$tmp/s.sh" "$target" >/dev/null || { rm -rf "$tmp"; return 1; }
  while IFS= read -r chunk <&3 || [ -n "$chunk" ]; do
    printf 'mkdir -p "$(dirname %s)"; printf %%s %s >> %s.b64\n' "$dest" "$chunk" "$dest" > "$tmp/s.sh"
    ssm_run "$tmp/s.sh" "$target" >/dev/null || { rm -rf "$tmp"; return 1; }
    part=$((part + 1))
  done 3< "$tmp/chunks"
  printf 'base64 -d %s.b64 > %s && rm %s.b64 && [ "$(sha256sum %s | cut -d" " -f1)" = %s ] && echo "put %s (%s parts) ok"\n' \
    "$dest" "$dest" "$dest" "$dest" "$sum" "$dest" "$part" > "$tmp/s.sh"
  ssm_first "$tmp/s.sh" "$target"
  rm -rf "$tmp"
}

# 보안 그룹 규칙 추가. 이미 있으면 넘어간다
sg_allow_group() { # <대상 SG> <포트> <출발 SG> <설명>
  aws ec2 authorize-security-group-ingress --group-id "$1" --ip-permissions \
    "IpProtocol=tcp,FromPort=$2,ToPort=$2,UserIdGroupPairs=[{GroupId=$3,Description=$4}]" >/dev/null 2>&1 || true
}
sg_allow_cidr() { # <대상 SG> <포트> <CIDR> <설명>
  aws ec2 authorize-security-group-ingress --group-id "$1" --ip-permissions \
    "IpProtocol=tcp,FromPort=$2,ToPort=$2,IpRanges=[{CidrIp=$3,Description=$4}]" >/dev/null 2>&1 || true
}
sg_revoke_group() { # <대상 SG> <포트> <출발 SG>
  aws ec2 revoke-security-group-ingress --group-id "$1" --ip-permissions \
    "IpProtocol=tcp,FromPort=$2,ToPort=$2,UserIdGroupPairs=[{GroupId=$3}]" >/dev/null 2>&1 || true
}

# 상태 파일에 KEY=VALUE를 쓴다(있으면 바꾼다)
state_set() { # <파일> <키> <값>
  if grep -q "^$2=" "$1"; then sed -i "s|^$2=.*|$2=$3|" "$1"; else printf '%s=%s\n' "$2" "$3" >> "$1"; fi
}
state_unset() { # <파일> <키>
  sed -i "/^$2=/d" "$1"
}

# ssm_first <스크립트> <인스턴스> [제한 초]: ssm_run의 출력 첫 줄만 보여 준다.
# "ssm_run ... | head -1"은 head가 먼저 닫으면 SIGPIPE로 실패해 set -e·pipefail 스크립트가 조용히 멈춘다
ssm_first() {
  local o r=0
  o=$(ssm_run "$@") || r=$?
  head -1 <<< "$o"
  return $r
}
