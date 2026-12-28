# 위굴 GCP 모니터링

앱 배포와 독립적으로 관리한다. 기존 프로젝트의 알림 채널을 사용하며 VM, 방화벽, 계정 권한은 바꾸지 않는다. GitHub Actions는 가상 입력으로 계획과 경보 식만 검증한다.

## 적용 단계

| `mode` | 적용 전 확인 | 새로 감시할 항목 |
| --- | --- | --- |
| `external` 기본 | HTTPS 도메인, VM ID와 수신 채널 확인 | 3개 지역의 TLS·HTTP 200·JSON `status=UP`, 검사 결과 공백, VM CPU |
| `vm` | [수집기](https://github.com/SaGongSa-404/404_BE/pull/289) 설치 후 같은 VM의 heartbeat 2회 이상 확인 | 메모리, 루트 디스크, 내부 헬스, 풀, HTTP 5xx, 수집 중단 |
| `full` | [정합성 점검](https://github.com/SaGongSa-404/404_BE/pull/286) 및 [DB·수집 집계](https://github.com/SaGongSa-404/404_BE/pull/287) 활성화, 수집기의 `--full` 적용 및 지표 확인 | DB 연결, 점검 실패·만료, 정합성 위반·자료 누락, 쇼핑몰별 성공률과 대기 시간 |

- 최초 적용 전 같은 대상의 기존 정책·검사를 확인한다. [알림 채널](https://docs.cloud.google.com/monitoring/support/notification-options?hl=ko)의 활성 상태와 수신자를 검토한다. 이미 관리 중이면 반드시 기존 Terraform 상태 디렉터리를 재사용한다.
- 저장소 루트에서 `./infra/monitoring/verify.sh`를 실행한다. Terraform, Python 3, Docker가 필요하다. 가상 프로젝트만 사용한다.
- 실제 적용은 인증된 작업 환경에서 한다. 새 작업 디렉터리는 프로젝트별로 한 곳만 만든다. 아래 변수 값은 저장소 외부에 보관한다. VM ID와 채널 ID는 숫자 문자열이다. host에는 HTTPS 도메인만 쓴다.

```bash
umask 077
: "${TF_VAR_project_id:?먼저 프로젝트 ID를 지정하세요}"
state="$HOME/.local/state/404_BE/monitoring/$TF_VAR_project_id"
mkdir -p "$state"
cp infra/monitoring/*.tf infra/monitoring/.terraform.lock.hcl "$state/"
cd "$state"
# terraform.tfvars.json 또는 TF_VAR_* 환경변수로 project_id, host, instance_id, channel_id, mode 지정
terraform init -lockfile=readonly
GOOGLE_OAUTH_ACCESS_TOKEN="$(gcloud auth print-access-token)" && export GOOGLE_OAUTH_ACCESS_TOKEN
terraform plan -out=change.tfplan
# 대상과 변경 범위를 검토한 뒤에만 적용
terraform apply change.tfplan
terraform plan -detailed-exitcode
unset GOOGLE_OAUTH_ACCESS_TOKEN
```

상태와 계획 파일을 저장소에 넣지 않는다. 상태 파일은 접근을 제한해 백업한다. 적용 후 재계획 종료 코드 0과 각 정책의 수신 채널을 확인한다. Metrics Explorer에서 `monitoring.googleapis.com/uptime_check/check_passed`를 검사 ID와 지역별로 확인한다. 첫 표본 전에는 [신호 누락 경보](https://docs.cloud.google.com/monitoring/alerts/metric-absence)가 아직 동작하지 않을 수 있다. 실제 수신은 승인된 별도 시험으로 확인한다.

## 운영 기준

HTTPS 검사 2곳 이상이 2분간 실패하거나 전 지역 신호가 10분간 없으면 공개 응답, 인증서, Caddy와 내부 Actuator를 대조한다. CPU 90% 초과 10분은 배포 시간과 겹치는지 확인한다. 내부 관리 포트를 외부에 열지 않는다.

추가 단계의 [경보 조건](signals.tf)은 초기 기준이다. 사이트별 15분 표본 5건 이상에서 성공률 80% 미만 또는 대기 p95가 30초를 초과하는 상태가 2분간 이어지면 조사한다. 점검 실패 시 수집 경로를 먼저 복구한다. 이상 건수는 원본과 재대조하며 사용자 데이터를 자동으로 고치지 않는다. 정상화 후 새 표본으로 회복을 확인한다.

단계를 낮추면 해당 단계의 추가 경보가 삭제되므로 계획을 검토한다. 기본 경보까지 철회할 때는 같은 상태의 `terraform plan -destroy`에서 이 구성의 자원만 포함됐는지 확인한다. 수집기 중단은 별도다.

## 비용

[Google 요금표](https://cloud.google.com/products/observability/pricing)에서 기존 사용량과 적용 시점을 확인한다. 3개 지역에서 매분 31일간 검사하면 133,920회다. 프로젝트당 월 100만 회의 무료 검사량을 공유한다. 추가 단계는 직접 쓴 숫자 지표를 [PromQL](https://docs.cloud.google.com/monitoring/promql)로 조회한다. 관리형 Prometheus 수집을 켜지 않는다. 사용자 정의 지표의 결제 계정별 무료 사용량, 초과 비용, 정책별 과금 시작일과 네트워크 비용도 확인한다.
