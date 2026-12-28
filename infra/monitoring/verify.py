"""Exercise the exact queries in the Terraform plans, including absence and low traffic."""
import json
from pathlib import Path

for mode, count in [("external", 3), ("vm", 9), ("full", 15)]:
    resources = json.loads(Path(f"{mode}.json").read_text())["planned_values"]["root_module"]["resources"]
    assert len(resources) == count
    for item in resources:
        config = item["values"]
        if item["type"] == "google_monitoring_uptime_check_config":
            assert config["http_check"][0]["validate_ssl"] and config["period"] == "60s"
            assert json.loads(config["content_matchers"][0]["content"]) == "UP"
        else:
            assert item["type"] == "google_monitoring_alert_policy"
            assert config["notification_channels"] == ["projects/wigul-example/notificationChannels/4567890"]

rules = {r["index"]: r["values"]["conditions"][0]["condition_prometheus_query_language"][0]["query"]
         for r in resources if r["name"] == "signal"}
tests = []


def case(rule, expected, **inputs):
    series = []
    for metric, value in inputs.items():
        labels = 'monitored_resource="gce_instance",project_id="wigul-example",instance_id="1234567890"'
        if metric.startswith(("wait_", "import_")) and metric != "import_up":
            labels += ',site="musinsa"'
        if metric in ("integrity_violations", "integrity_uncertain"):
            labels += ',rule="budget_spend"'
        series.append({"series": "custom_googleapis_com:wigul_" + metric + "{" + labels + "}",
                       "values": value if isinstance(value, str) else f"{value}x12"})
    tests.append({"name": f"{rule}-{len(tests)}", "interval": "1m", "input_series": series,
                  "promql_expr_test": [{"expr": f"count({rules[rule]}) or vector(0)", "eval_time": "12m",
                                        "exp_samples": [{"labels": "{}", "value": expected}]}]})


case("missing", 1, heartbeat="1 _x11")
case("missing", 0, heartbeat=1)
case("internal", 1, health_up=1, scrape_up=0)
case("database", 1, database_up=0)
case("memory", 1, memory_ratio=0.91)
case("disk", 0, disk_ratio=0.85)
case("pool", 1, pool_pending=1, pool_ratio=0.1)
case("errors", 1, http_5xx_total="0+1x12")
case("errors", 0, http_5xx_total="5x6 0x5")
case("checks", 1, integrity_up=0, import_up=1)
case("integrity", 1, integrity_violations=1, integrity_up=1)
case("integrity", 0, integrity_violations=1, integrity_up=0)
case("uncertain", 1, integrity_uncertain=1, integrity_up=1)
case("success", 0, import_success_ratio=0.2, import_samples=4, import_up=1)
case("success", 1, import_success_ratio=0.2, import_samples=5, import_up=1)
case("wait", 1, wait_p95_seconds=31, wait_samples=5, import_up=1)
case("wait", 0, wait_p95_seconds=31, wait_samples=5, import_up=0)
Path("test.yml").write_text(json.dumps({"tests": tests}))
