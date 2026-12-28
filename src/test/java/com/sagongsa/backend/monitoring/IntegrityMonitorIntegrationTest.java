package com.sagongsa.backend.monitoring;

import static org.assertj.core.api.Assertions.assertThat;

import com.sagongsa.backend.support.PostgreSqlContainerTest;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.io.IOException;
import java.time.Clock;
import javax.sql.DataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;

@SpringBootTest
class IntegrityMonitorIntegrationTest extends PostgreSqlContainerTest {
	@Autowired private JdbcTemplate jdbc;
	private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
	private IntegrityMonitor monitor;

	@BeforeEach
	void setUp(@Autowired PlatformTransactionManager manager) throws IOException {
		jdbc.execute("truncate table users cascade");
		monitor = new IntegrityMonitor(jdbc, manager, registry, Clock.systemUTC());
	}

	@Test
	void separatesMissingSamplesFromViolationsAndUnknownPrices() {
		monitor.refresh();
		assertThat(registry.get("wigul.integrity.rows").gauges()).hasSize(8 * 3);
		assertThat(count("budget_spend", "samples")).isZero();
		seedGo();
		monitor.refresh();
		assertThat(count("budget_spend", "samples")).isOne();
		assertThat(count("budget_spend", "violations")).isZero();
		assertThat(count("item_result", "violations")).isZero();

		jdbc.update("update budget_cycles set spent_amount = 0");
		jdbc.update("update saved_items set status = 'STOP'");
		monitor.refresh();
		assertThat(count("budget_spend", "violations")).isOne();
		assertThat(count("item_result", "violations")).isOne();
		assertThat(jdbc.queryForObject("select spent_amount from budget_cycles", Integer.class)).isZero();

		jdbc.update("update purchase_decisions set final_price = null");
		monitor.refresh();
		assertThat(count("budget_spend", "violations")).isZero();
		assertThat(count("budget_spend", "uncertain")).isOne();
		assertThat(count("decision_budget", "uncertain")).isOne();
		jdbc.update("delete from purchase_decisions");
		monitor.refresh();
		assertThat(count("item_result", "violations")).isOne();
		assertThat(count("budget_spend", "uncertain")).isZero();
	}

	@Test
	void detectsStaleJobsAndRemindersEvenWhenWorkersAreIdle() {
		seedGo();
		jdbc.execute("""
			insert into reminder_schedules (id, user_id, item_id, decision_id, reminder_type, scheduled_for,
			                                status, created_at, updated_at)
			select gen_random_uuid(), user_id, item_id, id, 'REGRET_CHECK_7_DAYS', now() - interval '12 minutes',
			       'SCHEDULED', now(), now() from purchase_decisions
			""");
		jdbc.execute("""
			insert into shopping_import_jobs (id, user_id, request_json, request_hash, status, created_at, updated_at)
			select gen_random_uuid(), id, '{}', state, state, now() - age, now() from users
			cross join (values ('PENDING', interval '11 minutes'), ('RUNNING', interval '1 minute')) v(state, age)
			""");
		monitor.refresh();
		assertThat(count("stalled_import", "samples")).isEqualTo(2);
		assertThat(count("stalled_import", "violations")).isOne();
		assertThat(count("overdue_reminder", "violations")).isOne();
		assertThat(count("stop_schedule", "violations")).isZero();

		jdbc.update("update purchase_decisions set result = 'STOP', changed_at = now() - interval '1 day'");
		jdbc.update("update saved_items set status = 'STOP'");
		jdbc.execute("""
			insert into notifications (id, user_id, item_id, decision_id, notification_type, title, body, created_at, updated_at)
			select gen_random_uuid(), user_id, item_id, id, 'REGRET_CHECK_FOLLOW_UP', 'test', 'test', now(), now()
			from purchase_decisions
			""");
		monitor.refresh();
		assertThat(count("stop_schedule", "violations")).isOne();
		assertThat(count("followup_after_stop", "violations")).isOne();
		assertThat(count("overdue_reminder", "violations")).isZero();
		jdbc.update("update reminder_schedules set status = 'SENT', sent_at = now()");
		monitor.refresh();
		assertThat(count("sent_without_inapp", "violations")).isOne();
	}

	@Test
	void doesNotReportSuccessOrClearPreviousFindingsOnLockTimeout(@Autowired DataSource source) throws Exception {
		seedGo();
		jdbc.update("update budget_cycles set spent_amount = 0");
		monitor.refresh();
		var last = registry.get("wigul.integrity.last.success.seconds").gauge();
		var up = registry.get("wigul.integrity.up").gauge();
		double previous = last.value();
		assertThat(previous).isPositive();
		try (var gate = source.getConnection(); var statement = gate.createStatement()) {
			gate.setAutoCommit(false);
			statement.execute("lock table budget_cycles in access exclusive mode");
			monitor.refresh();
			assertThat(up.value()).isZero();
			assertThat(last.value()).isEqualTo(previous);
			assertThat(count("budget_spend", "violations")).isOne();
			gate.rollback();
		}
		monitor.refresh();
		assertThat(up.value()).isOne();
	}

	private double count(String rule, String kind) {
		return registry.get("wigul.integrity.rows").tags("rule", rule, "kind", kind).gauge().value();
	}

	private void seedGo() {
		jdbc.execute("""
			insert into users (id, status, onboarding_status, created_at, updated_at)
			values (gen_random_uuid(), 'ACTIVE', 'COMPLETED', now(), now());
			insert into budget_cycles (id, user_id, year_month, monthly_budget_amount, spent_amount,
			                           warning_threshold_rate, created_at, updated_at)
			select gen_random_uuid(), id, '2026-06', 500000, 15000, 80, now(), now() from users;
			insert into saved_items (id, user_id, input_source, title, category, status, created_at, updated_at)
			select gen_random_uuid(), id, 'DIRECT_INPUT', 'test', 'ETC', 'GO', now(), now() from users;
			insert into purchase_decisions (id, user_id, item_id, budget_cycle_id, result, final_price,
			                                rationality_result, self_check_yes_count, decided_at, created_at, updated_at)
			select gen_random_uuid(), i.user_id, i.id, b.id, 'GO', 15000, 'RATIONAL', 1, now(), now(), now()
			from saved_items i join budget_cycles b on b.user_id = i.user_id
			""");
	}
}
