package com.sagongsa.backend.monitoring;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.MultiGauge;
import io.micrometer.core.instrument.Tags;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

@Component
@ConditionalOnProperty(name = "app.monitoring.integrity.enabled", havingValue = "true")
class IntegrityMonitor {
	private static final Logger log = LoggerFactory.getLogger(IntegrityMonitor.class);
	private final ScheduledExecutorService timer = Executors.newSingleThreadScheduledExecutor(
		Thread.ofPlatform().daemon().name("integrity-monitor").factory());
	private final JdbcTemplate jdbc;
	private final TransactionTemplate readOnly;
	private final Clock clock;
	private final String sql;
	private final MultiGauge rows;
	private volatile long lastSuccess;
	private volatile double up = Double.NaN;

	IntegrityMonitor(JdbcTemplate jdbc, PlatformTransactionManager manager, MeterRegistry registry, Clock clock)
			throws IOException {
		this.jdbc = jdbc;
		this.clock = clock;
		this.readOnly = new TransactionTemplate(manager);
		readOnly.setReadOnly(true);
		readOnly.setTimeout(6);
		sql = new ClassPathResource("ops/integrity.sql").getContentAsString(StandardCharsets.UTF_8);
		rows = MultiGauge.builder("wigul.integrity.rows").register(registry);
		registry.gauge("wigul.integrity.up", this, monitor -> monitor.up);
		registry.gauge("wigul.integrity.last.success.seconds", this, monitor -> monitor.lastSuccess);
	}

	@PostConstruct
	void start() {
		// 스크레이프나 알림 워커에서 전 기간 쿼리를 실행하지 않는다.
		timer.scheduleWithFixedDelay(this::refresh, 1, 5, TimeUnit.MINUTES);
	}

	@PreDestroy
	void stop() {
		timer.shutdownNow();
	}

	void refresh() {
		try {
			List<MultiGauge.Row<?>> next = new ArrayList<>();
			readOnly.executeWithoutResult(status -> {
				jdbc.execute("set transaction read only");
				jdbc.execute("set local lock_timeout = '500ms'");
				jdbc.execute("set local statement_timeout = '5s'");
				jdbc.execute("set local max_parallel_workers_per_gather = 0");
				jdbc.query(sql, rs -> {
					String rule = rs.getString("rule");
					for (String kind : List.of("samples", "violations", "uncertain")) {
						next.add(MultiGauge.Row.of(Tags.of("rule", rule, "kind", kind), rs.getLong(kind)));
					}
				});
			});
			if (next.isEmpty()) {
				throw new IllegalStateException("Empty integrity report");
			}
			rows.register(next, true);
			lastSuccess = clock.instant().getEpochSecond();
			up = 1;
		} catch (RuntimeException ex) {
			up = 0;
			log.warn("Integrity check failed, retaining last successful sample ({})", ex.getClass().getSimpleName());
		}
	}
}
