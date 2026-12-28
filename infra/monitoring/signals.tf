# The VM writes bounded scalar gauges. Cloud Monitoring can query these with PromQL
# without running a Prometheus server or ingesting Managed Prometheus samples.
locals {
  target = "monitored_resource=\"gce_instance\",project_id=\"${var.project_id}\",instance_id=\"${var.instance_id}\""
  m = { for key in [
    "heartbeat", "memory_ratio", "disk_ratio", "health_up", "scrape_up", "pool_ratio", "pool_pending",
    "http_5xx_total", "database_up", "import_up", "integrity_up", "integrity_violations", "integrity_uncertain",
    "import_samples", "import_success_ratio", "wait_samples", "wait_p95_seconds"
  ] : key => "custom_googleapis_com:wigul_${key}{${local.target}}" }

  vm_rules = {
    missing = ["수집기 10분 무응답", "absent_over_time(${local.m.heartbeat}[10m])", "0s",
    "VM 상태, 수집 타이머와 Monitoring 쓰기 권한을 확인하세요. 신호가 없으면 상태는 미확인입니다."]
    internal = ["내부 헬스 또는 지표 수집 실패", "(${local.m.health_up} == 0) or (${local.m.scrape_up} == 0)", "180s",
    "배포 중인지 먼저 확인하고 주 서버의 내부 Actuator와 DB 연결을 대조하세요."]
    memory = ["가용 메모리 10% 미만", "${local.m.memory_ratio} > 0.9", "600s",
    "MemAvailable, 스왑과 동시 실행 중인 프로세스를 확인하세요."]
    disk = ["루트 디스크 85% 초과", "${local.m.disk_ratio} > 0.85", "300s",
    "DB, 로그, 업로드와 이전 배포 파일의 증가량을 확인하세요. 데이터 삭제 전 복구 경로를 확인하세요."]
    pool = ["DB 풀 포화 또는 연결 대기", "(${local.m.pool_ratio} >= 0.9) or (${local.m.pool_pending} > 0)", "180s",
    "DB 응답 시간, 잠금 및 대기 중인 연결을 확인하세요."]
    errors = ["10분간 HTTP 5xx 3건 이상", "increase(${local.m.http_5xx_total}[10m]) >= 3", "0s",
    "배포 시각과 서버 로그의 요청 ID를 대조하세요. 재시작 직후에는 집계 공백이 있을 수 있습니다."]
  }
  full_rules = {
    database = ["앱의 DB 연결 확인 실패", "${local.m.database_up} == 0", "120s",
    "DB 가용성과 풀 대기를 함께 확인하세요. 공개 헬스 성공만으로 DB를 판단할 수 없습니다."]
    checks = ["점검 실패 또는 결과 만료", "(${local.m.integrity_up} == 0) or (${local.m.import_up} == 0)", "120s",
    "내부 점검 옵션, 마지막 성공 시각과 DB 대기를 확인하세요. 직전 값으로 정상 판정을 내리지 마세요."]
    integrity = ["데이터 정합성 위반", "(${local.m.integrity_violations} > 0) and on() (${local.m.integrity_up} == 1)", "0s",
    "해당 규칙의 표본과 과거 위반을 확인하고 읽기 전용 SQL로 재검증하세요. 자동 보정을 금지합니다."]
    uncertain = ["대조 자료 누락", "(${local.m.integrity_uncertain} > 0) and on() (${local.m.integrity_up} == 1)", "600s",
    "누락된 연결과 가격을 확인하세요. 위반이 없다고 단정하지 마세요."]
    success = ["쇼핑몰별 성공률 80% 미만", "(${local.m.import_success_ratio} < 0.8) and on(site) (${local.m.import_samples} >= 5) and on() (${local.m.import_up} == 1)", "120s",
    "최근 15분간 완료한 사용자 요청 기준입니다. 실패 원인과 캐시·공유 결과를 확인하세요."]
    wait = ["쇼핑몰별 대기 p95 30초 초과", "(${local.m.wait_p95_seconds} > 30) and on(site) (${local.m.wait_samples} >= 5) and on() (${local.m.import_up} == 1)", "120s",
    "대표 작업의 대기 시간과 10분 초과 미완료 건수를 대조하세요."]
  }
  rules = merge(var.mode == "external" ? {} : local.vm_rules, var.mode == "full" ? local.full_rules : {})
}

resource "google_monitoring_alert_policy" "signal" {
  for_each              = local.rules
  display_name          = "Wigul | ${each.value[0]}"
  combiner              = "OR"
  notification_channels = local.channels
  conditions {
    display_name = each.value[0]
    condition_prometheus_query_language {
      query                     = each.value[1]
      duration                  = each.value[2]
      evaluation_interval       = "60s"
      disable_metric_validation = true
    }
  }
  documentation {
    mime_type = "text/markdown"
    content   = each.value[3]
  }
}
