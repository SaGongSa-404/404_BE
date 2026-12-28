# VM 내부 지표 수집기

Debian 12의 주 서버에서 분당 한 번 실행한다. 루트 디스크 사용률, 가용 메모리, 내부 Actuator, Hikari와 HTTP 5xx 누계를 읽는다. `--full`은 [정합성 점검](https://github.com/SaGongSa-404/404_BE/pull/286)과 [쇼핑 집계](https://github.com/SaGongSa-404/404_BE/pull/287)를 모두 활성화한 뒤에만 쓴다. DB와 업로드가 다른 마운트에 있으면 루트 사용률만으로는 부족하다.

1. [VM 서비스 계정과 Monitoring 쓰기 권한](https://docs.cloud.google.com/monitoring/agent/ops-agent/authorization)을 확인한다. 키 파일은 만들지 않는다. 기존 관리 포트는 `127.0.0.1:9090`으로 유지한다.
2. Debian의 `python3-prometheus-client` 패키지를 준비한다. 이 디렉터리에서 `python3 -m unittest -v`, `python3 -I collector.py`를 실행한다. 기본 실행은 내부 진단만 하며 메타데이터나 클라우드 API에 요청하지 않는다. `health_up`, `scrape_up`은 1이어야 한다.
3. 비용과 VM 여유 자원을 확인한 뒤 승인된 VM에서만 아래 명령을 실행한다. 타이머를 시작하면 `--send`로 [Cloud Monitoring API](https://docs.cloud.google.com/monitoring/api/ref_v3/rest/v3/projects.timeSeries/create)에 전송한다.

```bash
sudo install -d /opt/wigul-monitor
sudo install -m 0644 collector.py /opt/wigul-monitor/
sudo install -m 0644 wigul-metrics.service wigul-metrics.timer /etc/systemd/system/
sudo systemctl daemon-reload
sudo systemctl enable --now wigul-metrics.timer
```

4. `systemctl list-timers wigul-metrics.timer`, `journalctl -u wigul-metrics.service -n 20`와 Metrics Explorer에서 같은 VM의 `custom.googleapis.com/wigul/heartbeat`가 두 번 이상 갱신되는지 확인한다. 주 지표 쓰기가 실패하면 그 주기의 신호를 보내지 않는다. [알림 정책](https://github.com/SaGongSa-404/404_BE/issues/282)은 이때부터 해당 단계로 설정한다.
5. 전체 모드는 `sudo systemctl edit wigul-metrics.service`로 아래 설정을 추가한다. 다음 실행에 적용된다. 집계가 만료되면 점검 실패로 표시하고 만료된 결과를 다시 보내지 않는다.

```ini
[Service]
ExecStart=
ExecStart=/usr/bin/python3 -I /opt/wigul-monitor/collector.py --send --full
```

중지할 때는 먼저 알림 설정을 외부 단계로 되돌리고 `sudo systemctl disable --now wigul-metrics.timer`를 실행한다. 기존 채널은 그대로 둔다.

[과금 기준](https://cloud.google.com/products/observability/pricing)은 사용자 정의 숫자 지표 한 점당 8바이트다. 31일간 매분 실행하면 VM 전용 8개는 약 2.7 MiB, 전체 최대 75개는 약 25.6 MiB다. 결제 계정의 무료 한도는 다른 프로젝트와 공유하며 초과 시 과금된다. 관리형 Prometheus 수집이나 별도 로그 전송은 설정하지 않는다.
