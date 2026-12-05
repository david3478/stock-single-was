# 측정 수집 스택 (ADR 0017)

QAS 2 비교 측정을 실시간으로 보고(Grafana), 측정 뒤 계산한 E2E까지 같은 화면에 넣는다.

```
[부하 생성기] k6 ──remote write──▶ [수집용 EC2] Prometheus ◀──5초 수집── [앱 EC2] 관리 포트 8081 /actuator/prometheus
      node_exporter ◀────────────────────────────┤                      node_exporter 9100
                                                  ├── mysqld_exporter ──▶ [RDS] SHOW GLOBAL STATUS
                                       Grafana 3000 ◀── 내 IP만
```

| 파일 | 내용 |
|---|---|
| `compose.yml` | Prometheus(5초 수집, remote write 수신), E2E 전용 Prometheus, Grafana(익명 읽기 전용), mysqld_exporter |
| `prometheus.yml.tmpl` | 수집 대상. `${APP_HOST}`, `${APP_MGMT_PORT}`, `${GEN_HOST}`를 채워 `prometheus.yml`로 만든다 |
| `grafana/` | 데이터소스와 대시보드(`dashboards/qas2.json`) 자동 등록 |
| `e2e.sql`, `e2e-backfill.sh` | 측정 뒤 E2E를 1초 단위로 계산해 E2E 전용 Prometheus에 주문을 보낸 시각으로 넣는다 |
| `export-metrics.py` | 측정 회차의 시스템 지표를 CSV로(수집용 EC2에서 실행) |

만들어지는 파일(`prometheus.yml`, `mysqld-exporter.cnf`, `.env`, `backfill/`, `analysis/`)은 git에 올리지 않는다.

## AWS

```bash
deploy/monitoring-up.sh     # 앱 EC2, 생성기, RDS가 켜져 있어야 한다. 다시 실행해도 된다
deploy/monitoring-down.sh   # 수집용 EC2(데이터 포함), 보안 그룹, node_exporter, RDS exporter 계정 삭제
```

- 수집용 EC2: `m7i.large`(버스트형 아님), 앱과 같은 서브넷·AZ, 태그 `Project=stock-single-was`. 약 $0.12/시간.
- 보안 그룹: Grafana 3000은 내 IP만, Prometheus 9090은 생성기만. 앱 EC2의 8081·9100, 생성기의 9100, RDS 3306은 수집용 EC2에서만.
- 비밀번호: Grafana 관리자는 Parameter Store `/stock-single-was/grafana-admin-password`. RDS 조회 계정 `exporter`는 띄울 때마다 새 비밀번호를 만들어 수집용 EC2 파일에만 둔다.

## k6 결과 보내기

```bash
k6 run -o experimental-prometheus-rw --tag testid=<run> \
  -e K6_PROMETHEUS_RW_SERVER_URL=http://<수집용 EC2 사설 IP>:9090/api/v1/write \
  -e 'K6_PROMETHEUS_RW_TREND_STATS=p(50),p(99),max' ...
```

## 측정 뒤 E2E 넣기

측정 기록을 `loadtest/analysis/load.sh`로 RDS의 `measure` 스키마에 넣은 뒤, 수집용 EC2에서 실행한다.

```bash
cd /opt/mon && MYSQL=./mysql.sh RUN=<run> BATCH=<1|100> ./e2e-backfill.sh
```

- 값은 판정과 같은 분류(`classify.sql`)로 계산한다. 실패(체결 알림을 못 받음)도 넣고, 300ms 초과로 센다. 백분위에서는 60초로 둔다.
- 결과 파일(`backfill/e2e-<run>.om`)이 남는다. 대시보드 E2E 패널 제목에 "측정 후 계산"이라고 적혀 있다.
- E2E 전용 Prometheus(`prometheus-e2e`)에 넣고 그것만 재시작한다. 수집용 Prometheus에 넣고 재시작하면 가장 늦은 블록보다 이전의 실시간 수집 기록(WAL)이 버려져 측정 구간의 지표가 사라진다(ADR 0017).

## 로컬에서 확인

```bash
# 앱: deploy/compose.yml + compose.local-db.yml, MANAGEMENT_HOST_PORT=9081(앞단 포트와 겹치지 않게), MEASURE_ENABLED=true
docker run -d --name local-node-exporter -p 9100:9100 prom/node-exporter:v1.9.1
cd deploy/monitoring
APP_HOST=host.docker.internal APP_MGMT_PORT=9081 GEN_HOST=host.docker.internal \
  envsubst '${APP_HOST} ${APP_MGMT_PORT} ${GEN_HOST}' < prometheus.yml.tmpl > prometheus.yml
printf '[client]\nhost=mysql\nport=3306\nuser=root\npassword=<로컬 root 비밀번호>\n' > mysqld-exporter.cnf
printf 'GRAFANA_ADMIN_PASSWORD=localadmin\n' > .env
# mysqld_exporter가 로컬 MySQL 컨테이너에 닿도록 앱 네트워크(stock-single-was-deploy_default)에 붙이는 override를 함께 준다
docker compose up -d     # Grafana http://localhost:3000
```
