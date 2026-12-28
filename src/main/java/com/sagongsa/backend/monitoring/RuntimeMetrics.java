package com.sagongsa.backend.monitoring;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.MultiGauge;
import io.micrometer.core.instrument.Tags;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnProperty(name = "app.monitoring.runtime.enabled", havingValue = "true")
class RuntimeMetrics {
	private static final Logger log = LoggerFactory.getLogger(RuntimeMetrics.class);
	private static final String RECENT_IMPORTS = """
		with finished as (
			select case when source_site in ('oliveyoung','musinsa','29cm','ably','kream','bunjang','zigzag','daangn','naver')
			            then source_site else 'other' end as site,
			       status,
			       case when leader_job_id is null and attempt_count > 0 and started_at >= created_at
			            then extract(epoch from started_at - created_at) end as wait_seconds
			from public.shopping_import_jobs
			where status in ('SUCCEEDED', 'FAILED')
			  and completed_at between now() - interval '15 minutes' and now()
		)
		select site, count(*) filter (where status = 'SUCCEEDED') as succeeded,
		       count(*) filter (where status = 'FAILED') as failed, count(wait_seconds) as started,
		       percentile_disc(0.95) within group (order by wait_seconds) as wait_p95
		from finished group by site
		""";

	private final ScheduledExecutorService timer = Executors.newSingleThreadScheduledExecutor(
		Thread.ofPlatform().daemon().name("runtime-metrics").factory());
	private final DataSource dataSource;
	private final Clock clock;
	private final MultiGauge completed;
	private final MultiGauge waitSamples;
	private final MultiGauge waitP95;
	private volatile double databaseUp = Double.NaN;
	private volatile double importsUp = Double.NaN;
	private volatile long lastSuccess;

	RuntimeMetrics(DataSource dataSource, MeterRegistry registry, Clock clock) {
		this.dataSource = dataSource;
		this.clock = clock;
		completed = MultiGauge.builder("wigul.import.completed").register(registry);
		waitSamples = MultiGauge.builder("wigul.import.wait.samples").register(registry);
		waitP95 = MultiGauge.builder("wigul.import.wait.p95.seconds").register(registry);
		registry.gauge("wigul.database.up", this, metrics -> metrics.databaseUp);
		registry.gauge("wigul.import.up", this, metrics -> metrics.importsUp);
		registry.gauge("wigul.import.last.success.seconds", this, metrics -> metrics.lastSuccess);
	}

	@PostConstruct
	void start() {
		timer.scheduleWithFixedDelay(this::refresh, 15, 60, TimeUnit.SECONDS);
	}

	@PreDestroy
	void stop() {
		timer.shutdownNow();
	}

	void refresh() {
		boolean connected = false;
		try (Connection connection = dataSource.getConnection()) {
			if (!connection.isValid(2)) {
				throw new SQLException("Database probe failed");
			}
			connected = true;
			databaseUp = 1;
			sampleImports(connection);
			lastSuccess = clock.instant().getEpochSecond();
			importsUp = 1;
		} catch (SQLException | RuntimeException ex) {
			databaseUp = connected ? 1 : 0;
			importsUp = 0;
			log.warn("Runtime metrics failed, database available={} ({})", connected, ex.getClass().getSimpleName());
		}
	}

	private void sampleImports(Connection connection) throws SQLException {
		List<MultiGauge.Row<?>> results = new ArrayList<>();
		List<MultiGauge.Row<?>> samples = new ArrayList<>();
		List<MultiGauge.Row<?>> waits = new ArrayList<>();
		connection.setReadOnly(true);
		try (var statement = connection.prepareStatement(RECENT_IMPORTS)) {
			statement.setQueryTimeout(3);
			try (var rows = statement.executeQuery()) {
				while (rows.next()) {
					Tags site = Tags.of("site", rows.getString("site"));
					results.add(MultiGauge.Row.of(site.and("outcome", "succeeded"), rows.getLong("succeeded")));
					results.add(MultiGauge.Row.of(site.and("outcome", "failed"), rows.getLong("failed")));
					long started = rows.getLong("started");
					samples.add(MultiGauge.Row.of(site, started));
					if (started > 0) {
						waits.add(MultiGauge.Row.of(site, rows.getDouble("wait_p95")));
					}
				}
			}
		}
		completed.register(results, true);
		waitSamples.register(samples, true);
		waitP95.register(waits, true);
	}
}
