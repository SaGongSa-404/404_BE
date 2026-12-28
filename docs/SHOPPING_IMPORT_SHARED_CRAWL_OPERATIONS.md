# 쇼핑 가져오기 요청 병합·단기 캐시 운영

## 동작

- 사용자별 job은 각각 생성한다.
- 동일한 `crawl_key`의 대표 job이 `PENDING` 또는 `RUNNING`이면 새 job은 follower로 연결한다.
- worker는 대표 job만 크롤링하고 성공·실패 결과를 follower 전체에 전파한다.
- 대표 job 완료 후 성공 결과는 5분, 실패 결과는 30초 동안 재사용한다.
- follower 응답의 `originalUrl`은 각 사용자가 제출한 원본 URL을 유지한다.

## 캐시 키

상품번호가 확실한 사이트만 `사이트 + 상품번호`를 사용한다.

- OliveYoung: `goodsNo`
- Musinsa, 29CM, KREAM, Bunjang: `/products/{id}`
- Ably: `/goods/{id}`
- Zigzag: `/catalog/products/{id}`

그 외 URL은 추적 파라미터를 제거하지 않은 원본 URL 전체의 SHA-256을 사용한다. 캐시 키 생성은 요청 URL이나 저장 URL을 변경하지 않는다.

## 환경변수

| 환경변수 | 기본값 | 설명 |
|---|---:|---|
| `SHOPPING_IMPORT_COALESCING_ENABLED` | `true` | 활성 대표 job에 동일 상품 요청 병합 |
| `SHOPPING_IMPORT_CACHE_ENABLED` | `true` | 완료된 성공·실패 결과 단기 재사용 |
| `SHOPPING_IMPORT_CACHE_SUCCESS_TTL` | `PT5M` | 성공 결과 TTL |
| `SHOPPING_IMPORT_CACHE_FAILURE_TTL` | `PT30S` | 실패 결과 TTL |
| `MANAGEMENT_SERVER_ADDRESS` | `127.0.0.1` | 관리 endpoint bind 주소 |
| `MANAGEMENT_SERVER_PORT` | `9090` | 관리 endpoint 포트 |

환경변수 변경 후 애플리케이션을 재시작해야 적용된다. 장애 시 병합과 캐시를 각각 `false`로 설정해 독립적으로 비활성화할 수 있다.

QA의 8080/8081 무중단 배포에서는 두 애플리케이션이 잠시 동시에 실행된다. systemd의 8080 본 서비스는 `9090`, 8081 standby는 workflow가 명시한 `9091`을 사용한다. 배포 완료 후 standby의 `8081`과 `9091`은 함께 종료된다.

직전 배포 실패로 Caddy가 8081 standby를 바라보는 경우 workflow가 먼저 복구한다. 8080을 임시 관리 포트 `9091`로 기동해 트래픽을 되돌리고 기존 standby를 종료한 뒤, 새 standby는 `9092`에서 검증한다. 최종 전환에서는 8080 본 서비스를 다시 `9090`으로 정리한다.

## Prometheus 지표

관리 endpoint는 기본적으로 서버 localhost에서만 접근한다.

```bash
curl -fsS http://127.0.0.1:9090/actuator/prometheus
```

| Micrometer 이름 | Prometheus 이름 | 태그 |
|---|---|---|
| `shopping.import.cache.lookups` | `shopping_import_cache_lookups_total` | `site`, `outcome=success_hit\|failure_hit\|miss` |
| `shopping.import.coalesced` | `shopping_import_coalesced_total` | `site` |
| `shopping.import.crawls` | `shopping_import_crawls_total` | `site` |
| `shopping.import.upstream.rejections` | `shopping_import_upstream_rejections_total` | `site`, `status=403\|429` |
| `shopping.import.queue.wait` | `shopping_import_queue_wait_seconds` | `site` |

사이트별 5분 캐시 적중률:

```promql
sum by (site) (rate(shopping_import_cache_lookups_total{outcome=~"success_hit|failure_hit"}[5m]))
/
sum by (site) (rate(shopping_import_cache_lookups_total[5m]))
```

사이트별 실제 크롤링 처리량:

```promql
sum by (site) (rate(shopping_import_crawls_total[5m]))
```

사이트별 403·429:

```promql
sum by (site, status) (increase(shopping_import_upstream_rejections_total[5m]))
```

사이트별 큐 대기 p95:

```promql
histogram_quantile(
  0.95,
  sum by (le, site) (rate(shopping_import_queue_wait_seconds_bucket[5m]))
)
```

## 운영 확인

1. `crawls`가 요청 수보다 줄었는지 확인한다.
2. `coalesced`와 cache hit가 증가하는지 확인한다.
3. 403·429가 증가하면 해당 사이트의 실제 크롤링 수와 함께 확인한다.
4. cache hit 없이 큐 대기 p95만 증가하면 서로 다른 상품 요청이 처리량보다 빠르게 유입된 상황이다.
5. 잘못된 상품 결과 공유가 의심되면 캐시를 먼저 끄고, 계속되면 요청 병합도 끈다.

## 운영 중 DB 및 최근 15분 수집 결과

주 서버에 `APP_MONITORING_RUNTIME_ENABLED=true`를 설정하면 시작 15초 후, 이후 실행 종료 60초 뒤마다 별도 스레드에서 DB 연결과 완료 작업을 조회한다. 기본값은 꺼짐이다. 조회는 3초로 제한한다. 부하가 크면 옵션을 해제하고 재시작한다. 지표는 기존 내부 `/actuator/prometheus`로만 제공한다.

| 지표 | 판단 방법 |
| --- | --- |
| `wigul_database_up` | 풀에서 연결을 얻어 검증하면 1, 실패하면 0이다. 대기 요청은 `hikaricp_connections_pending`으로 본다. |
| `wigul_import_up`, `wigul_import_last_success_seconds` | 1이고 최근 5분 안에 성공했는지 먼저 확인한다. 실패 시 직전 집계가 남는다. |
| `wigul_import_completed{site,outcome}` | 15분 안에 완료한 사용자 요청별 성공률은 `succeeded / (succeeded + failed)`이다. 캐시와 공유 결과도 포함한다. 작업 완료만으로 가격 정확도를 알 수 없다. |
| `wigul_import_wait_samples{site}`, `wigul_import_wait_p95_seconds{site}` | 위 완료 건 중 직접 실행한 대표 작업의 생성부터 마지막 실행 시작까지의 대기 시간이다. 캐시·공유 결과와 시간이 유효하지 않은 건은 제외한다. |

지원 목록 밖의 사이트는 `other`로 합친다. 표본이 없을 때는 해당 비율과 대기 시간을 판정하지 않는다. 이미 완료된 작업의 집계이므로 현재 대기 중인 작업은 별도로 점검한다.
