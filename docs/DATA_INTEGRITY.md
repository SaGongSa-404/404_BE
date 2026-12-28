# 위굴 데이터 정합성 점검

[점검 SQL](../src/main/resources/ops/integrity.sql)은 한 시점의 건수만 읽는다. 첫 실행은 복구본과 읽기 전용 계정에서 한다. 저장소 루트에서 승인된 접속 설정을 사용한다.

```bash
PGOPTIONS='-c default_transaction_read_only=on -c lock_timeout=500ms -c statement_timeout=5s -c max_parallel_workers_per_gather=0' \
  psql -X -v ON_ERROR_STOP=1 -f src/main/resources/ops/integrity.sql
```

부하를 확인한 뒤 주 서버에만 `APP_MONITORING_INTEGRITY_ENABLED=true`를 설정한다. 기본값은 꺼짐이다. 첫 점검은 시작 1분 뒤, 다음 점검은 이전 실행 종료 5분 뒤다. 전 기간 조회가 부담되면 옵션을 끄고 복구본에서 재확인한다.

- 내부 `/actuator/prometheus`의 `wigul_integrity_up`이 1이고 `wigul_integrity_last_success_seconds`가 최근 12분 안이어야 한다. 실패 시 이전 집계를 유지한다. 미수집·기한 초과·실패는 미확인으로 처리한다.
- `wigul_integrity_rows{rule,kind}`에서 `samples`가 0이면 표본이 없다. `uncertain`은 연결이나 가격 근거가 부족한 건수다. `violations`가 1 이상이면 원본과 대조한다. 규칙마다 단위가 다르고 서로 겹치므로 합산하지 않는다.
- `budget_spend`는 월 예산별 GO 합계를 대조한다. `decision_budget`과 `item_result`로 결정의 연결·소유자·상품 상태를 함께 확인한다. GO만으로 실제 결제 여부는 알 수 없다.
- `stop_schedule`, `overdue_reminder`, `sent_without_inapp`, `followup_after_stop`은 7일 예약, 10분 초과 지연과 인앱 기록을 확인한다. 마지막 정정 뒤 생성된 후속 알림만 판별할 수 있다. 기기 수신 여부는 별도다.
- `stalled_import`는 생성 후 10분을 넘긴 대기·진행 작업 수다. 공유 작업도 사용자 요청별로 센다.

운영자는 점검 시각, 배포 버전, 규칙별 수치를 남기고 같은 SQL을 재실행한다. 기존 위반과 새 위반을 구분해 문제가 계속되는 쓰기나 발송의 확대를 보류한다. 복구본에서 변경 이력과 정책을 대조하고, 보정은 별도 승인 후 진행한다. 원인을 차단하고 재점검으로 새 위반이 없음을 확인한 뒤 재개한다.

이 규칙은 V24 예산 집계 기준이다. [실구매 기록 PR #265](https://github.com/SaGongSa-404/404_BE/pull/265) 등 새 지출 원천을 도입할 때는 그 변경과 함께 대조식과 테스트도 수정한다.
