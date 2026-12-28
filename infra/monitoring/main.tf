variable "project_id" {
  type = string
  validation {
    condition     = can(regex("^[a-z][a-z0-9-]{4,28}[a-z0-9]$", var.project_id))
    error_message = "Use the project ID, not its name or number."
  }
}

variable "instance_id" {
  type = string
  validation {
    condition     = can(regex("^[0-9]+$", var.instance_id))
    error_message = "Use the numeric Compute Engine instance ID as a string."
  }
}

variable "channel_id" {
  type = string
  validation {
    condition     = can(regex("^[0-9]+$", var.channel_id))
    error_message = "Use the existing notification channel ID in this project."
  }
}

variable "host" {
  type = string
  validation {
    condition     = can(regex("^[a-z0-9][a-z0-9.-]*[.][a-z]{2,}$", var.host))
    error_message = "Provide a public DNS name without a scheme, port or path."
  }
}

variable "mode" {
  type    = string
  default = "external"
  validation {
    condition     = contains(["external", "vm", "full"], var.mode)
    error_message = "Choose external, vm or full."
  }
}

provider "google" {
  project = var.project_id
}

locals {
  channels = ["projects/${var.project_id}/notificationChannels/${var.channel_id}"]
  uptime_filter = join(" AND ", [
    "resource.type = \"uptime_url\"",
    "metric.type = \"monitoring.googleapis.com/uptime_check/check_passed\"",
    "metric.label.check_id = \"${google_monitoring_uptime_check_config.api.uptime_check_id}\""
  ])
}

resource "google_monitoring_uptime_check_config" "api" {
  display_name     = "Wigul HTTPS health"
  timeout          = "10s"
  period           = "60s"
  selected_regions = ["ASIA_PACIFIC", "EUROPE", "USA_OREGON"]

  monitored_resource {
    type   = "uptime_url"
    labels = { project_id = var.project_id, host = var.host }
  }
  http_check {
    path         = "/health"
    port         = 443
    use_ssl      = true
    validate_ssl = true
    accepted_response_status_codes {
      status_value = 200
    }
  }
  content_matchers {
    content = jsonencode("UP")
    matcher = "MATCHES_JSON_PATH"
    json_path_matcher {
      json_path    = "$.status"
      json_matcher = "EXACT_MATCH"
    }
  }
}

resource "google_monitoring_alert_policy" "availability" {
  display_name          = "Wigul | 공개 HTTPS 장애 또는 점검 공백"
  combiner              = "OR"
  notification_channels = local.channels

  conditions {
    display_name = "2곳 이상에서 2분간 HTTPS 확인 실패"
    condition_threshold {
      filter          = local.uptime_filter
      duration        = "120s"
      comparison      = "COMPARISON_GT"
      threshold_value = 1
      aggregations {
        alignment_period     = "60s"
        per_series_aligner   = "ALIGN_NEXT_OLDER"
        cross_series_reducer = "REDUCE_COUNT_FALSE"
      }
    }
  }
  conditions {
    display_name = "첫 수집 이후 전체 지역에서 10분간 신호 없음"
    condition_absent {
      filter   = local.uptime_filter
      duration = "600s"
      aggregations {
        alignment_period     = "60s"
        per_series_aligner   = "ALIGN_NEXT_OLDER"
        cross_series_reducer = "REDUCE_COUNT"
      }
    }
  }
  documentation {
    mime_type = "text/markdown"
    content   = "외부에서 /health의 TLS, HTTP 200, status=UP을 확인하고 Caddy와 내부 Actuator 상태를 비교하세요. 점검 공백이면 먼저 수집 경로를 확인하세요."
  }
}

resource "google_monitoring_alert_policy" "cpu" {
  display_name          = "Wigul | VM CPU 사용률"
  combiner              = "OR"
  notification_channels = local.channels
  conditions {
    display_name = "10분간 CPU 90% 초과"
    condition_threshold {
      filter = join(" AND ", [
        "resource.type = \"gce_instance\"",
        "resource.label.instance_id = \"${var.instance_id}\"",
        "metric.type = \"compute.googleapis.com/instance/cpu/utilization\""
      ])
      comparison      = "COMPARISON_GT"
      threshold_value = 0.9
      duration        = "600s"
      aggregations {
        alignment_period   = "60s"
        per_series_aligner = "ALIGN_MEAN"
      }
    }
  }
  documentation {
    mime_type = "text/markdown"
    content   = "배포 시간, 요청량, 수집 작업 적체를 확인하세요. 원인을 찾기 전에 프로세스를 반복 재시작하지 마세요."
  }
}
