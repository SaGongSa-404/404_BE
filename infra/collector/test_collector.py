import json
import unittest
from unittest.mock import patch

import collector

BASIC = """
hikaricp_connections_max{pool="test"} 10
hikaricp_connections_pending{pool="test"} 1
hikaricp_connections_active{pool="test"} 9
http_server_requests_seconds_count{status="503",uri="/private"} 2
http_server_requests_seconds_count{status="500",uri="/secret"} 1
http_server_requests_seconds_count{status="200",uri="/private"} 300
"""
FULL = BASIC + """
wigul_database_up 1
wigul_import_up 1
wigul_import_last_success_seconds 999
wigul_integrity_up 1
wigul_integrity_last_success_seconds 999
""" + "".join(f'wigul_integrity_rows{{rule="{r}",kind="{k}"}} 1\n'
              for r in collector.RULES for k in ("samples", "violations", "uncertain")) + "".join(
    f'wigul_import_completed{{site="{s}",outcome="succeeded"}} 7\n'
    f'wigul_import_completed{{site="{s}",outcome="failed"}} 3\n'
    f'wigul_import_wait_samples{{site="{s}"}} 5\n'
    f'wigul_import_wait_p95_seconds{{site="{s}"}} 35\n'
    for s in (*collector.SITES, "private-site"))


class CollectorTest(unittest.TestCase):
    def test_bounded_points_and_labels(self):
        with patch("collector.local", side_effect=['{"status":"UP"}', FULL]), patch("collector.time.time", return_value=1000):
            points = collector.collect(True)
        self.assertEqual(len(points), 75)
        self.assertEqual(points["health_up",], 1)
        self.assertEqual(points["http_5xx_total",], 3)
        self.assertEqual(points["pool_ratio",], 0.9)
        self.assertEqual(points["import_success_ratio", "musinsa"], 0.7)
        self.assertEqual(points["wait_p95_seconds", "musinsa"], 35)
        payload = json.dumps(list(collector.series(points, {})))
        for label in ("secret", "private", "uri", "pool=", "outcome"):
            self.assertNotIn(label, payload)

    def test_expired_results_are_not_resent(self):
        points = collector.metrics(FULL, True, 2000)
        self.assertEqual(points["integrity_up",], 0)
        self.assertEqual(points["import_up",], 0)
        self.assertNotIn(("integrity_violations", "budget_spend"), points)
        self.assertNotIn(("import_success_ratio", "musinsa"), points)
        self.assertNotIn(("database_up",), collector.metrics(BASIC, True, 2000))
        self.assertNotIn(("import_up",), collector.metrics(FULL, False, 1000))
        idle = collector.metrics(FULL.split("wigul_import_completed")[0], True, 1000)
        self.assertEqual(idle["import_samples", "musinsa"], 0)
        self.assertNotIn(("import_success_ratio", "musinsa"), idle)

    def test_unreachable_or_incomplete_actuator_still_reports_host(self):
        with patch("collector.local", side_effect=[TimeoutError(), ""]):
            points = collector.collect(False)
        self.assertEqual(points["health_up",], 0)
        self.assertEqual(points["scrape_up",], 0)
        self.assertIn(("memory_ratio",), points)
        self.assertNotIn(("http_5xx_total",), points)

    @patch("collector.metadata", side_effect=["testproject", "123", "zones/test-a", '{"access_token":"dummy"}'])
    @patch("collector.request")
    def test_heartbeat_only_after_successful_write(self, request, metadata):
        collector.send({("heartbeat",): 1, ("health_up",): 0})
        self.assertEqual(request.call_count, 2)
        for call, name in zip(request.call_args_list, ("health_up", "heartbeat")):
            _, path, _, body = call.args
            self.assertEqual(path, "/v3/projects/testproject/timeSeries")
            point, = json.loads(body)["timeSeries"]
            self.assertEqual(point["metric"]["type"], "custom.googleapis.com/wigul/" + name)
            self.assertEqual(point["resource"]["labels"]["zone"], "test-a")
            self.assertNotIn("dummy", body)

    @patch("collector.metadata", side_effect=["testproject", "123", "zones/test-a", '{"access_token":"dummy"}'])
    @patch("collector.request", side_effect=OSError())
    def test_rejected_batch_skips_heartbeat(self, request, metadata):
        with self.assertRaises(OSError):
            collector.send({("heartbeat",): 1, ("health_up",): 0})
        self.assertEqual(request.call_count, 1)
