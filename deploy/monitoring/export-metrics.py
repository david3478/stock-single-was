#!/usr/bin/env python3
"""측정 회차의 시스템 지표를 Prometheus에서 CSV로 내보낸다(ADR 0017). 수집용 EC2에서 실행한다.

    python3 export-metrics.py <시작 epoch s> <끝 epoch s> [간격 s] > metrics.csv

간격 기본 5초(수집 간격과 같다). 열: ts_s 다음 지표마다 한 열. 값이 없으면 빈칸.
1초 단위 CPU는 app-diag.sh(sar, 앱 EC2)와 s-run(sar, 생성기) 기록을 쓴다.
"""
import json
import os
import sys
import urllib.parse
import urllib.request

PROM = os.environ.get("PROM_URL", "http://localhost:9090") + "/api/v1/query_range"
R = "20s"  # 지표 4개 분량. Grafana의 $__rate_interval과 같다

QUERIES = [
    ("k6_order_rps", 'sum(rate(k6_http_reqs_total{name="order"}[%s]))' % R),
    ("k6_query_rps", 'sum(rate(k6_http_reqs_total{name!="order"}[%s]))' % R),
    ("k6_dropped_per_s", "sum(rate(k6_dropped_iterations_total[%s]))" % R),
    ("hikari_active", 'sum(hikaricp_connections_active{job="app"})'),
    ("hikari_pending", 'sum(hikaricp_connections_pending{job="app"})'),
    ("app_t1_commits_per_s", 'sum(rate(db_commits_total{job="app",tx="T1"}[%s]))' % R),
    ("app_t2_commits_per_s", 'sum(rate(db_commits_total{job="app",tx="T2"}[%s]))' % R),
    ("db_commits_per_s", 'rate(mysql_global_status_commands_total{command="commit"}[%s])' % R),
    ("db_redo_fsyncs_per_s", "rate(mysql_global_status_innodb_os_log_fsyncs[%s])" % R),
    ("db_row_lock_waits_per_s", "rate(mysql_global_status_innodb_row_lock_waits[%s])" % R),
    ("db_threads_running", "mysql_global_status_threads_running"),
    ("batch_size_avg", "sum(rate(matching_batch_size_sum[%s])) / sum(rate(matching_batch_size_count[%s]))" % (R, R)),
    ("app_cpu", '1 - avg(rate(node_cpu_seconds_total{job="node",role="app",mode="idle"}[%s]))' % R),
    ("gen_cpu", '1 - avg(rate(node_cpu_seconds_total{job="node",role="gen",mode="idle"}[%s]))' % R),
    ("app_process_cpu", 'max(process_cpu_usage{job="app"})'),
]


def query(expr, start, end, step):
    params = urllib.parse.urlencode({"query": expr, "start": start, "end": end, "step": step})
    with urllib.request.urlopen(PROM + "?" + params, timeout=30) as resp:
        data = json.load(resp)
    result = data["data"]["result"]
    return {int(float(t)): v for t, v in result[0]["values"]} if result else {}


def main():
    step = int(sys.argv[3]) if len(sys.argv) > 3 else 5
    # 간격에 맞춰 시작을 내린다. Prometheus는 시작부터 간격마다 값을 준다
    start, end = int(sys.argv[1]) // step * step, int(sys.argv[2])
    series = [(name, query(expr, start, end, step)) for name, expr in QUERIES]
    print(",".join(["ts_s"] + [name for name, _ in series]))
    for ts in range(start, end + 1, step):
        print(",".join([str(ts)] + [s.get(ts, "") for _, s in series]))


if __name__ == "__main__":
    main()
