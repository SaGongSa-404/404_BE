package com.sagongsa.backend.monitoring;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.sagongsa.backend.support.PostgreSqlContainerTest;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Clock;
import javax.sql.DataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;

@SpringBootTest
class RuntimeMetricsIntegrationTest extends PostgreSqlContainerTest {
	@Autowired private JdbcTemplate jdbc;
	private final SimpleMeterRegistry registry = new SimpleMeterRegistry();

	@BeforeEach
	void setUp() {
		jdbc.execute("truncate table users cascade");
	}

	@Test
	void measuresUserResultsAndWorkerWaitsSeparately(@Autowired DataSource source) {
		var metrics = new RuntimeMetrics(source, registry, Clock.systemUTC());
		metrics.refresh();
		assertThat(registry.get("wigul.database.up").gauge().value()).isOne();
		assertThat(registry.get("wigul.import.up").gauge().value()).isOne();
		assertThat(registry.find("wigul.import.completed").gauges()).isEmpty();
		jdbc.execute("""
			insert into users (id, status, onboarding_status, created_at, updated_at)
			values (gen_random_uuid(), 'ACTIVE', 'COMPLETED', now(), now());
			insert into shopping_import_jobs (id, user_id, source_site, request_hash, request_json,
			                                  status, result_json, error_code, attempt_count, created_at,
			                                  started_at, completed_at, updated_at)
			select gen_random_uuid(), u.id, site, 'test', '{}', status_code,
			       case when status_code = 'SUCCEEDED' then '{}'::jsonb end,
			       case when status_code = 'FAILED' then 'TEST' end, attempts,
			       now() - age - interval '3 minutes', now() - age - interval '3 minutes' + wait,
			       now() - age, now()
			from users u cross join (values
				('musinsa', 'SUCCEEDED', 1, interval '1 minute', interval '2 seconds'),
				('musinsa', 'FAILED',    1, interval '5 minutes', interval '35 seconds'),
				('musinsa', 'SUCCEEDED', 0, interval '3 minutes', interval '60 seconds'),
				('musinsa', 'FAILED',    1, interval '16 minutes', interval '70 seconds'),
				('untrusted-site', 'SUCCEEDED', 0, interval '3 minutes', interval '90 seconds')
			) x(site, status_code, attempts, age, wait)
			""");
		metrics.refresh();
		assertThat(completed("musinsa", "succeeded")).isEqualTo(2);
		assertThat(completed("musinsa", "failed")).isOne();
		assertThat(completed("other", "succeeded")).isOne();
		assertThat(registry.get("wigul.import.completed").gauges()).hasSize(4);
		assertThat(registry.get("wigul.import.wait.samples").tag("site", "musinsa").gauge().value()).isEqualTo(2);
		assertThat(registry.get("wigul.import.wait.p95.seconds").tag("site", "musinsa").gauge().value()).isEqualTo(35);
		assertThat(registry.find("wigul.import.wait.p95.seconds").tag("site", "other").gauge()).isNull();

		jdbc.update("update shopping_import_jobs set completed_at = now() - interval '1 hour'");
		metrics.refresh();
		assertThat(registry.find("wigul.import.completed").gauges()).isEmpty();
		assertThat(registry.find("wigul.import.wait.p95.seconds").gauges()).isEmpty();
		assertThat(registry.get("wigul.import.last.success.seconds").gauge().value()).isPositive();
	}

	@Test
	void distinguishesConnectionFailureFromQueryFailure() throws SQLException {
		var source = mock(DataSource.class);
		var connection = mock(Connection.class);
		when(source.getConnection()).thenThrow(new SQLException()).thenReturn(connection);
		when(connection.isValid(2)).thenReturn(true);
		when(connection.prepareStatement(org.mockito.ArgumentMatchers.anyString())).thenThrow(new SQLException());

		var metrics = new RuntimeMetrics(source, registry, Clock.systemUTC());
		metrics.refresh();
		assertThat(registry.get("wigul.database.up").gauge().value()).isZero();
		assertThat(registry.get("wigul.import.up").gauge().value()).isZero();
		metrics.refresh();
		assertThat(registry.get("wigul.database.up").gauge().value()).isOne();
		assertThat(registry.get("wigul.import.up").gauge().value()).isZero();
		assertThat(registry.get("wigul.import.last.success.seconds").gauge().value()).isZero();
	}

	private double completed(String site, String outcome) {
		return registry.get("wigul.import.completed").tags("site", site, "outcome", outcome).gauge().value();
	}
}
