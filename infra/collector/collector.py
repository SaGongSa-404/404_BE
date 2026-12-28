"""One local sample. No metadata request or cloud write unless --send is explicit."""

import argparse
import datetime as dt
import http.client
import json
import math
import shutil
import sys
import time
from contextlib import closing
from pathlib import Path

from prometheus_client.parser import text_string_to_metric_families

SITES = ("oliveyoung", "musinsa", "29cm", "ably", "kream", "bunjang", "zigzag", "daangn", "naver", "other")
RULES = ("budget_spend", "decision_budget", "item_result", "stop_schedule", "overdue_reminder",
         "sent_without_inapp", "followup_after_stop", "stalled_import")
POOL = ("hikaricp_connections_active", "hikaricp_connections_max", "hikaricp_connections_pending")
LIMIT = 2 * 1024 * 1024


def request(connection, path, headers=None, body=None):
    with closing(connection):
        connection.request("POST" if body else "GET", path, body, headers or {})
        response = connection.getresponse()
        if response.status != 200:
            raise OSError(f"HTTP {response.status}")
        data = response.read(LIMIT + 1)
        if len(data) > LIMIT:
            raise ValueError("Oversized response")
        return data.decode()


def local(endpoint):
    return request(http.client.HTTPConnection("127.0.0.1", 9090, timeout=5), "/actuator/" + endpoint)


def metrics(text, full, now):
    # Only the fields below leave the VM. Never forward arbitrary labels or route names.
    values = {}
    errors = 0
    for family in text_string_to_metric_families(text):
        for sample in family.samples:
            name, labels, value = sample.name, sample.labels, sample.value
            if not math.isfinite(value):
                continue
            if name == "http_server_requests_seconds_count" and labels.get("status", "").startswith("5"):
                errors += value
            if name in POOL or name.startswith(("wigul_integrity_", "wigul_database_", "wigul_import_")):
                key = (name, *[labels[k] for k in ("site", "outcome", "rule", "kind") if k in labels])
                if key in values:
                    raise ValueError("Ambiguous series")
                values[key] = value
    maximum = values["hikaricp_connections_max",]
    result = {
        ("http_5xx_total",): errors,
        ("pool_ratio",): values["hikaricp_connections_active",] / maximum,
        ("pool_pending",): values["hikaricp_connections_pending",],
    }
    if not full:
        return result

    def fresh(probe, seconds):
        prefix = f"wigul_{probe}_"
        age = now - values.get((prefix + "last_success_seconds",), 0)
        return values.get((prefix + "up",)) == 1 and 0 <= age <= seconds

    if ("wigul_database_up",) in values:
        result["database_up",] = values["wigul_database_up",]
    result["integrity_up",] = int(fresh("integrity", 720))
    result["import_up",] = int(fresh("import", 300) and ("database_up",) in result)
    if result["integrity_up",]:
        for rule in RULES:
            for kind in ("samples", "violations", "uncertain"):
                result["integrity_" + kind, rule] = values["wigul_integrity_rows", rule, kind]
    if result["import_up",]:
        for site in SITES:
            # Clear sample counts even when an inactive site's old ratio is still visible.
            result["import_samples", site] = result["wait_samples", site] = 0
            if ("wigul_import_wait_samples", site) not in values:
                continue
            success = values["wigul_import_completed", site, "succeeded"]
            total = success + values["wigul_import_completed", site, "failed"]
            if total:
                result["import_samples", site] = total
                result["import_success_ratio", site] = success / total
            waits = values["wigul_import_wait_samples", site]
            if waits:
                result["wait_samples", site] = waits
                result["wait_p95_seconds", site] = values["wigul_import_wait_p95_seconds", site]
    return result


def collect(full):
    memory = {line.split()[0]: int(line.split()[1]) for line in Path("/proc/meminfo").read_text().splitlines()}
    disk = shutil.disk_usage("/")
    result = {("heartbeat",): 1, ("memory_ratio",): 1 - memory["MemAvailable:"] / memory["MemTotal:"],
              ("disk_ratio",): 1 - disk.free / disk.total, ("health_up",): 0, ("scrape_up",): 0}
    try:
        result["health_up",] = int(json.loads(local("health"))["status"] == "UP")
    except (OSError, ValueError, KeyError, TypeError, http.client.HTTPException) as exc:
        print("Health check failed", type(exc).__name__, file=sys.stderr)
    try:
        result.update(metrics(local("prometheus"), full, time.time()))
        result["scrape_up",] = 1
    except (OSError, ValueError, KeyError, ZeroDivisionError, http.client.HTTPException) as exc:
        print("Metrics check failed", type(exc).__name__, file=sys.stderr)
    return result


def series(points, resource):
    timestamp = dt.datetime.now(dt.timezone.utc).isoformat()
    for key, value in points.items():
        name = key[0]
        labels = {}
        if len(key) == 2:
            labels["rule" if name.startswith("integrity_") else "site"] = key[1]
        yield {"metric": {"type": "custom.googleapis.com/wigul/" + name, "labels": labels},
               "resource": resource, "metricKind": "GAUGE", "valueType": "DOUBLE",
               "points": [{"interval": {"endTime": timestamp}, "value": {"doubleValue": float(value)}}]}


def metadata(key):
    return request(http.client.HTTPConnection("metadata.google.internal", timeout=2),
                   "/computeMetadata/v1/" + key, {"Metadata-Flavor": "Google"}).strip()


def send(points):
    project = metadata("project/project-id")
    resource = {"type": "gce_instance",
                "labels": {"project_id": project, "instance_id": metadata("instance/id"),
                           "zone": metadata("instance/zone").split("/")[-1]}}
    token = json.loads(metadata("instance/service-accounts/default/token"))["access_token"]
    # A partially rejected batch must not advance the heartbeat.
    measurements = dict(points)
    heartbeat = measurements.pop(("heartbeat",))
    for batch in (measurements, {("heartbeat",): heartbeat}):
        body = json.dumps({"timeSeries": list(series(batch, resource))}, allow_nan=False)
        request(http.client.HTTPSConnection("monitoring.googleapis.com", timeout=8),
                f"/v3/projects/{project}/timeSeries",
                {"Authorization": "Bearer " + token, "Content-Type": "application/json"}, body)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--send", action="store_true", help="write to this GCE project's Cloud Monitoring")
    parser.add_argument("--full", action="store_true", help="require runtime and integrity monitors")
    args = parser.parse_args()
    points = collect(args.full)
    if args.send:
        send(points)
    else:
        for key, value in sorted(points.items()):
            print(*key, value)


if __name__ == "__main__":
    main()
