package com.sagongsa.backend.decision;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.nullValue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sagongsa.backend.support.PostgreSqlContainerTest;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.time.YearMonth;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;

@SpringBootTest
@AutoConfigureMockMvc
class DecisionApiIntegrationTest extends PostgreSqlContainerTest {

	private static final String USER_ID_HEADER = "X-User-Id";
	private static final String DECISIONS_PATH = "/api/v1/decisions";
	private static final ZoneId SEOUL_ZONE = ZoneId.of("Asia/Seoul");

	@Autowired
	private MockMvc mockMvc;

	@Autowired
	private JdbcTemplate jdbcTemplate;

	@Autowired
	private ObjectMapper objectMapper;

	@Autowired
	private DecisionService decisionService;

	@Test
	void rollsBackEveryDecisionWriteWhenReminderPersistenceFails() throws Exception {
		UUID userId = createReadyUser();
		insertBudgetCycle(userId, YearMonth.now(SEOUL_ZONE).toString(), 500_000, 90_000);
		UUID itemId = insertSavedItem(userId, "Rollback target", "FASHION", "SAVED", 15_000);
		DecisionCompleteRequest request = objectMapper.readValue(
			decisionRequest(itemId, "GO", null, true, false, false, false), DecisionCompleteRequest.class);
		jdbcTemplate.execute("alter table reminder_schedules add constraint refactor_test_reject_reminder check (user_id <> '" + userId + "'::uuid)");
		try {
			org.assertj.core.api.Assertions.assertThatThrownBy(() -> decisionService.complete(userId, request))
				.isInstanceOf(org.springframework.dao.DataIntegrityViolationException.class);
			assertThat(queryString("select status from saved_items where id = ?", itemId)).isEqualTo("SAVED");
			assertThat(queryInteger("select spent_amount from budget_cycles where user_id = ?", userId)).isEqualTo(90_000);
			assertThat(queryInteger("select count(*) from purchase_decisions where user_id = ?", userId)).isZero();
			assertThat(queryInteger("select count(*) from mascot_state_events where user_id = ?", userId)).isZero();
			assertThat(queryString("select mascot_state from mascot_profiles where user_id = ?", userId)).isEqualTo("DEFAULT");
		} finally {
			jdbcTemplate.execute("alter table reminder_schedules drop constraint refactor_test_reject_reminder");
		}
	}

	@Test
	void concurrentDuplicateCompletionChangesBudgetOnlyOnce() throws Exception {
		UUID userId = createReadyUser();
		insertBudgetCycle(userId, YearMonth.now(SEOUL_ZONE).toString(), 500_000, 90_000);
		UUID itemId = insertSavedItem(userId, "Concurrent target", "FASHION", "SAVED", 15_000);
		DecisionCompleteRequest request = objectMapper.readValue(
			decisionRequest(itemId, "GO", null, true, false, false, false), DecisionCompleteRequest.class);
		var ready = new java.util.concurrent.CountDownLatch(2);
		var start = new java.util.concurrent.CountDownLatch(1);
		try (var executor = java.util.concurrent.Executors.newFixedThreadPool(2)) {
			java.util.concurrent.Callable<DecisionResultResponse> task = () -> {
				ready.countDown();
				if (!start.await(10, java.util.concurrent.TimeUnit.SECONDS)) throw new IllegalStateException("start timed out");
				return decisionService.complete(userId, request);
			};
			var first = executor.submit(task);
			var second = executor.submit(task);
			assertThat(ready.await(10, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
			start.countDown();
			assertThat(first.get(15, java.util.concurrent.TimeUnit.SECONDS).decisionId())
				.isEqualTo(second.get(15, java.util.concurrent.TimeUnit.SECONDS).decisionId());
		}
		assertThat(queryInteger("select spent_amount from budget_cycles where user_id = ?", userId)).isEqualTo(105_000);
		assertThat(queryInteger("select count(*) from purchase_decisions where user_id = ?", userId)).isEqualTo(1);
		assertThat(queryInteger("select count(*) from reminder_schedules where user_id = ?", userId)).isEqualTo(1);
	}

	@Test
	void changingMonthlyLimitWhileCompletingGoPreservesRecordedSpend() throws Exception {
		UUID userId = createReadyUser();
		String month = YearMonth.now(SEOUL_ZONE).toString();
		insertBudgetCycle(userId, month, 500_000, 0);
		UUID itemId = insertSavedItem(userId, "Concurrent item", "FASHION", "SAVED", 15_000);

		// 같은 예산 행에 GO가 먼저 대기하고 한도 변경이 뒤따르도록 순서를 고정한다.
		try (var executor = Executors.newFixedThreadPool(2);
			 var gate = Objects.requireNonNull(jdbcTemplate.getDataSource()).getConnection()) {
			gate.setAutoCommit(false);
			try (var statement = gate.prepareStatement(
				"select id from budget_cycles where user_id = ? and year_month = ? for update")) {
				statement.setObject(1, userId);
				statement.setString(2, month);
				try (var rows = statement.executeQuery()) {
					assertThat(rows.next()).isTrue();
				}
			}

			var decision = executor.submit(() -> mockMvc.perform(post(DECISIONS_PATH)
					.header(USER_ID_HEADER, userId)
					.contentType(MediaType.APPLICATION_JSON)
					.content(decisionRequest(itemId, "GO", 15_000, true, false, false, false)))
				.andExpect(status().isCreated()));
			awaitBudgetWaiters(1);
			var budget = executor.submit(() -> mockMvc.perform(patch("/api/v1/users/me/budget")
					.header(USER_ID_HEADER, userId)
					.contentType(MediaType.APPLICATION_JSON)
					.content("""
						{"monthlyBudget":600000}
						"""))
				.andExpect(status().isOk()));
			awaitBudgetWaiters(2);
			gate.rollback();
			decision.get(15, TimeUnit.SECONDS);
			budget.get(15, TimeUnit.SECONDS);
		}

		int goSum = queryInteger("select sum(final_price) from purchase_decisions where user_id = ? and result = 'GO'", userId);
		assertThat(goSum).isEqualTo(15_000);
		assertThat(queryInteger("select spent_amount from budget_cycles where user_id = ? and year_month = ?", userId, month))
			.isEqualTo(goSum);
		mockMvc.perform(get("/api/v1/home/summary").header(USER_ID_HEADER, userId))
			.andExpect(status().isOk())
			.andExpect(jsonPath("$.budget.monthlyBudgetAmount").value(600_000))
			.andExpect(jsonPath("$.budget.spentAmount").value(goSum));
		mockMvc.perform(get("/api/v1/users/me/stats").param("yearMonth", month).header(USER_ID_HEADER, userId))
			.andExpect(status().isOk())
			.andExpect(jsonPath("$.spentAmount").value(goSum));
	}

	private void awaitBudgetWaiters(int expected) {
		Awaitility.await().atMost(Duration.ofSeconds(10)).untilAsserted(() ->
			assertThat(queryInteger("""
				select count(*) from pg_stat_activity
				where datname = current_database() and pid <> pg_backend_pid()
				  and wait_event_type = 'Lock' and query ilike '%budget_cycles%'
				""")).isEqualTo(expected));
	}

	@BeforeEach
	void setUp() {
		jdbcTemplate.execute("truncate table users cascade");
	}

	@Test
	void completesGoDecisionAndSchedulesReminder() throws Exception {
		UUID userId = createReadyUser();
		String yearMonth = YearMonth.now(SEOUL_ZONE).toString();
		insertBudgetCycle(userId, yearMonth, 500_000, 90_000);
		UUID itemId = insertSavedItem(userId, "Decision target", "FASHION", "SAVED", 15_000);
		insertPreviousGoDecision(userId, "Previous fashion", "FASHION", 20_000);

		mockMvc.perform(post(DECISIONS_PATH)
				.header(USER_ID_HEADER, userId)
				.contentType(MediaType.APPLICATION_JSON)
				.content(decisionRequest(itemId, "GO", null, true, false, false, false)))
			.andExpect(status().isCreated())
			.andExpect(header().exists(HttpHeaders.LOCATION))
			.andExpect(jsonPath("$.itemId").value(itemId.toString()))
			.andExpect(jsonPath("$.itemStatus").value("GO"))
			.andExpect(jsonPath("$.result").value("GO"))
			.andExpect(jsonPath("$.finalPrice").value(15_000))
			.andExpect(jsonPath("$.budgetAfterAmount").value(105_000))
			.andExpect(jsonPath("$.budgetExhaustedAfter").value(false))
			.andExpect(jsonPath("$.budgetBecameExhausted").value(false))
			.andExpect(jsonPath("$.similarCategorySpendAmount").value(20_000))
			.andExpect(jsonPath("$.selfCheckYesCount").value(1))
			.andExpect(jsonPath("$.rationalityResult").value("RATIONAL"))
			.andExpect(jsonPath("$.mascot.state").value("SMILE"))
			.andExpect(jsonPath("$.mascot.message").value("합리적으로 잘 결정했어요"))
			.andExpect(jsonPath("$.reminder.status").value("SCHEDULED"))
			.andExpect(jsonPath("$.resultMessage").value("7일 뒤에 어떤지 물어볼게!"));

		assertThat(queryString("select status from saved_items where id = ?", itemId)).isEqualTo("GO");
		assertThat(queryInteger("select spent_amount from budget_cycles where user_id = ? and year_month = ?", userId, yearMonth))
			.isEqualTo(105_000);
		assertThat(queryInteger("select count(*) from purchase_decisions where item_id = ?", itemId)).isEqualTo(1);
		assertThat(queryInteger("select count(*) from self_check_answers")).isEqualTo(4);
		assertThat(queryInteger("select count(*) from reminder_schedules where item_id = ?", itemId)).isEqualTo(1);
		assertThat(queryString("select mascot_state from mascot_profiles where user_id = ?", userId)).isEqualTo("SMILE");
		assertThat(queryInteger("select count(*) from mascot_state_events where item_id = ?", itemId)).isEqualTo(1);
	}

	@Test
	void completesDecisionWithPreviousMonthBudgetWhenCurrentCycleIsMissing() throws Exception {
		UUID userId = createReadyUser();
		YearMonth currentMonth = YearMonth.now(SEOUL_ZONE);
		insertBudgetCycle(userId, currentMonth.minusMonths(1).toString(), 500_000, 120_000);
		UUID itemId = insertSavedItem(userId, "Rollover target", "FASHION", "SAVED", 40_000);

		mockMvc.perform(post(DECISIONS_PATH)
				.header(USER_ID_HEADER, userId)
				.contentType(MediaType.APPLICATION_JSON)
				.content(decisionRequest(itemId, "GO", null, true, false, false, false)))
			.andExpect(status().isCreated())
			.andExpect(jsonPath("$.budgetYearMonth").value(currentMonth.toString()))
			.andExpect(jsonPath("$.budgetAfterAmount").value(40_000))
			.andExpect(jsonPath("$.budgetExhaustedAfter").value(false));

		assertThat(queryInteger(
			"select monthly_budget_amount from budget_cycles where user_id = ? and year_month = ?",
			userId,
			currentMonth.toString()
		)).isEqualTo(500_000);
		assertThat(queryInteger(
			"select spent_amount from budget_cycles where user_id = ? and year_month = ?",
			userId,
			currentMonth.toString()
		)).isEqualTo(40_000);
	}

	@Test
	void returnsExistingDecisionResultWhenCompletingSameItemAgain() throws Exception {
		UUID userId = createReadyUser();
		insertBudgetCycle(userId, YearMonth.now(SEOUL_ZONE).toString(), 500_000, 90_000);
		UUID itemId = insertSavedItem(userId, "Idempotent target", "FASHION", "SAVED", 15_000);

		String firstBody = mockMvc.perform(post(DECISIONS_PATH)
				.header(USER_ID_HEADER, userId)
				.contentType(MediaType.APPLICATION_JSON)
				.content(decisionRequest(itemId, "GO", null, true, false, false, false)))
			.andExpect(status().isCreated())
			.andReturn()
			.getResponse()
			.getContentAsString();
		String firstDecisionId = objectMapper.readTree(firstBody).get("decisionId").asText();

		String secondBody = mockMvc.perform(post(DECISIONS_PATH)
				.header(USER_ID_HEADER, userId)
				.contentType(MediaType.APPLICATION_JSON)
				.content(decisionRequest(itemId, "GO", null, true, false, false, false)))
			.andExpect(status().isCreated())
			.andReturn()
			.getResponse()
			.getContentAsString();
		String secondDecisionId = objectMapper.readTree(secondBody).get("decisionId").asText();

		assertThat(secondDecisionId).isEqualTo(firstDecisionId);
		assertThat(queryInteger("select count(*) from purchase_decisions where item_id = ?", itemId)).isEqualTo(1);
	}

	@Test
	void completesStopIrrationalDecisionWithoutBudgetOrReminder() throws Exception {
		UUID userId = createReadyUser();
		String yearMonth = YearMonth.now(SEOUL_ZONE).toString();
		insertBudgetCycle(userId, yearMonth, 500_000, 90_000);
		UUID itemId = insertSavedItem(userId, "Stop target", "BEAUTY", "SAVED", 30_000);

		mockMvc.perform(post(DECISIONS_PATH)
				.header(USER_ID_HEADER, userId)
				.contentType(MediaType.APPLICATION_JSON)
				.content(decisionRequest(itemId, "STOP", null, true, true, false, false)))
			.andExpect(status().isCreated())
			.andExpect(jsonPath("$.itemStatus").value("STOP"))
			.andExpect(jsonPath("$.result").value("STOP"))
			.andExpect(jsonPath("$.finalPrice").value(nullValue()))
			.andExpect(jsonPath("$.budgetAfterAmount").value(90_000))
			.andExpect(jsonPath("$.budgetExhaustedAfter").value(false))
			.andExpect(jsonPath("$.budgetBecameExhausted").value(false))
			.andExpect(jsonPath("$.selfCheckYesCount").value(2))
			.andExpect(jsonPath("$.rationalityResult").value("IRRATIONAL"))
			.andExpect(jsonPath("$.mascot.state").value("VERY_HAPPY"))
			.andExpect(jsonPath("$.reminder").value(nullValue()));

		assertThat(queryString("select status from saved_items where id = ?", itemId)).isEqualTo("STOP");
		assertThat(queryInteger("select spent_amount from budget_cycles where user_id = ? and year_month = ?", userId, yearMonth))
			.isEqualTo(90_000);
		assertThat(queryInteger("select count(*) from reminder_schedules where item_id = ?", itemId)).isZero();
	}

	@Test
	void completesGoDecisionThatExhaustsBudget() throws Exception {
		UUID userId = createReadyUser();
		String yearMonth = YearMonth.now(SEOUL_ZONE).toString();
		insertBudgetCycle(userId, yearMonth, 100_000, 90_000);
		UUID itemId = insertSavedItem(userId, "Budget limit target", "FASHION", "SAVED", 10_000);

		String body = mockMvc.perform(post(DECISIONS_PATH)
				.header(USER_ID_HEADER, userId)
				.contentType(MediaType.APPLICATION_JSON)
				.content(decisionRequest(itemId, "GO", null, true, false, false, false)))
			.andExpect(status().isCreated())
			.andExpect(jsonPath("$.budgetAfterAmount").value(100_000))
			.andExpect(jsonPath("$.budgetExhaustedAfter").value(true))
			.andExpect(jsonPath("$.budgetBecameExhausted").value(true))
			.andReturn()
			.getResponse()
			.getContentAsString();
		String decisionId = objectMapper.readTree(body).get("decisionId").asText();

		mockMvc.perform(get(DECISIONS_PATH + "/{decisionId}/result", decisionId)
				.header(USER_ID_HEADER, userId))
			.andExpect(status().isOk())
			.andExpect(jsonPath("$.budgetExhaustedAfter").value(true))
			.andExpect(jsonPath("$.budgetBecameExhausted").value(false));
	}

	@Test
	void completesGoDecisionWhileBudgetAlreadyExhausted() throws Exception {
		UUID userId = createReadyUser();
		String yearMonth = YearMonth.now(SEOUL_ZONE).toString();
		insertBudgetCycle(userId, yearMonth, 100_000, 120_000);
		UUID itemId = insertSavedItem(userId, "Already exhausted target", "FASHION", "SAVED", 10_000);

		mockMvc.perform(post(DECISIONS_PATH)
				.header(USER_ID_HEADER, userId)
				.contentType(MediaType.APPLICATION_JSON)
				.content(decisionRequest(itemId, "GO", null, true, false, false, false)))
			.andExpect(status().isCreated())
			.andExpect(jsonPath("$.budgetAfterAmount").value(130_000))
			.andExpect(jsonPath("$.budgetExhaustedAfter").value(true))
			.andExpect(jsonPath("$.budgetBecameExhausted").value(false));
	}

	@Test
	void doesNotTreatZeroBudgetAsExhausted() throws Exception {
		UUID userId = createReadyUser();
		String yearMonth = YearMonth.now(SEOUL_ZONE).toString();
		insertBudgetCycle(userId, yearMonth, 0, 0);
		UUID itemId = insertSavedItem(userId, "Zero budget target", "FASHION", "SAVED", 10_000);

		mockMvc.perform(post(DECISIONS_PATH)
				.header(USER_ID_HEADER, userId)
				.contentType(MediaType.APPLICATION_JSON)
				.content(decisionRequest(itemId, "GO", null, true, false, false, false)))
			.andExpect(status().isCreated())
			.andExpect(jsonPath("$.budgetAfterAmount").value(10_000))
			.andExpect(jsonPath("$.budgetExhaustedAfter").value(false))
			.andExpect(jsonPath("$.budgetBecameExhausted").value(false));
	}

	@Test
	void getsDecisionResult() throws Exception {
		UUID userId = createReadyUser();
		insertBudgetCycle(userId, YearMonth.now(SEOUL_ZONE).toString(), 500_000, 0);
		UUID itemId = insertSavedItem(userId, "Readable target", "FOOD", "SAVED", 12_000);

		String body = mockMvc.perform(post(DECISIONS_PATH)
				.header(USER_ID_HEADER, userId)
				.contentType(MediaType.APPLICATION_JSON)
				.content(decisionRequest(itemId, "GO", 12_000, false, false, false, false)))
			.andExpect(status().isCreated())
			.andReturn()
			.getResponse()
			.getContentAsString();
		JsonNode json = objectMapper.readTree(body);
		String decisionId = json.get("decisionId").asText();
		jdbcTemplate.update(
			"""
			update mascot_profiles
			   set mascot_state = 'SAD',
			       last_reaction_message = '다른 결정의 최신 반응',
			       updated_at = ?
			 where user_id = ?
			""",
			OffsetDateTime.now(ZoneOffset.UTC),
			userId
		);

		mockMvc.perform(get(DECISIONS_PATH + "/{decisionId}/result", decisionId)
				.header(USER_ID_HEADER, userId))
			.andExpect(status().isOk())
			.andExpect(jsonPath("$.decisionId").value(decisionId))
			.andExpect(jsonPath("$.itemTitle").value("Readable target"))
			.andExpect(jsonPath("$.budgetAfterAmount").value(12_000))
			.andExpect(jsonPath("$.budgetExhaustedAfter").value(false))
			.andExpect(jsonPath("$.budgetBecameExhausted").value(false))
			.andExpect(jsonPath("$.rationalityResult").value("RATIONAL"))
			.andExpect(jsonPath("$.mascot.state").value("SMILE"))
			.andExpect(jsonPath("$.mascot.message").value("합리적으로 잘 결정했어요"))
			.andExpect(jsonPath("$.reminder.status").value("SCHEDULED"));
	}

	@Test
	void doesNotReactivateSentReminderWhenDecisionChangesBackToGo() throws Exception {
		UUID userId = createReadyUser();
		insertBudgetCycle(userId, YearMonth.now(SEOUL_ZONE).toString(), 500_000, 0);
		UUID itemId = insertSavedItem(userId, "Already reminded target", "FOOD", "SAVED", 12_000);

		String body = mockMvc.perform(post(DECISIONS_PATH)
				.header(USER_ID_HEADER, userId)
				.contentType(MediaType.APPLICATION_JSON)
				.content(decisionRequest(itemId, "GO", 12_000, false, false, false, false)))
			.andExpect(status().isCreated())
			.andReturn()
			.getResponse()
			.getContentAsString();
		String decisionId = objectMapper.readTree(body).get("decisionId").asText();
		OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC);
		jdbcTemplate.update(
			"""
			update reminder_schedules
			   set status = 'SENT',
			       sent_at = ?,
			       updated_at = ?
			 where decision_id = ?
			""",
			now,
			now,
			UUID.fromString(decisionId)
		);

		mockMvc.perform(patch(DECISIONS_PATH + "/{decisionId}/result", decisionId)
				.header(USER_ID_HEADER, userId)
				.contentType(MediaType.APPLICATION_JSON)
				.content("""
				{
					"result": "STOP",
					"changeReason": "마음이 바뀜"
				}
				"""))
			.andExpect(status().isOk());

		mockMvc.perform(patch(DECISIONS_PATH + "/{decisionId}/result", decisionId)
				.header(USER_ID_HEADER, userId)
				.contentType(MediaType.APPLICATION_JSON)
				.content("""
				{
					"result": "GO",
					"finalPrice": 12000,
					"changeReason": "다시 구매로 변경"
				}
				"""))
			.andExpect(status().isOk())
			.andExpect(jsonPath("$.reminder.status").value("SENT"));

		assertThat(queryString("select status from reminder_schedules where decision_id = ?", UUID.fromString(decisionId))).isEqualTo("SENT");
		assertThat(queryInteger("select count(*) from reminder_schedules where decision_id = ?", UUID.fromString(decisionId))).isEqualTo(1);
	}

	@Test
	void rejectsDuplicatedSelfCheckQuestion() throws Exception {
		UUID userId = createReadyUser();
		insertBudgetCycle(userId, YearMonth.now(SEOUL_ZONE).toString(), 500_000, 0);
		UUID itemId = insertSavedItem(userId, "Bad self-check target", "LIVING", "SAVED", 50_000);

		mockMvc.perform(post(DECISIONS_PATH)
				.header(USER_ID_HEADER, userId)
				.contentType(MediaType.APPLICATION_JSON)
				.content("""
				{
					"itemId": "%s",
					"result": "GO",
					"selfCheckAnswers": [
						{"questionCode": "NEED", "answerBoolean": true},
						{"questionCode": "NEED", "answerBoolean": false},
						{"questionCode": "BUDGET", "answerBoolean": false},
						{"questionCode": "DELAY", "answerBoolean": false}
					]
				}
				""".formatted(itemId)))
			.andExpect(status().isBadRequest())
			.andExpect(jsonPath("$.code").value("BAD_REQUEST"));
	}

	@Test
	void rejectsUnknownSelfCheckQuestionCode() throws Exception {
		UUID userId = createReadyUser();
		insertBudgetCycle(userId, YearMonth.now(SEOUL_ZONE).toString(), 500_000, 0);
		UUID itemId = insertSavedItem(userId, "Bad question target", "LIVING", "SAVED", 50_000);

		mockMvc.perform(post(DECISIONS_PATH)
				.header(USER_ID_HEADER, userId)
				.contentType(MediaType.APPLICATION_JSON)
				.content("""
				{
					"itemId": "%s",
					"result": "GO",
					"selfCheckAnswers": [
						{"questionCode": "NEED", "answerBoolean": true},
						{"questionCode": "BUDGET", "answerBoolean": false},
						{"questionCode": "UNKNOWN", "answerBoolean": false},
						{"questionCode": "DELAY", "answerBoolean": false}
					]
				}
				""".formatted(itemId)))
			.andExpect(status().isBadRequest())
			.andExpect(jsonPath("$.code").value("BAD_REQUEST"));
	}

	@Test
	void rejectsUnknownSelfCheckQuestionCodeOnUpdate() throws Exception {
		UUID userId = createReadyUser();
		insertBudgetCycle(userId, YearMonth.now(SEOUL_ZONE).toString(), 500_000, 0);
		UUID itemId = insertSavedItem(userId, "Update bad question target", "LIVING", "SAVED", 50_000);

		String body = mockMvc.perform(post(DECISIONS_PATH)
				.header(USER_ID_HEADER, userId)
				.contentType(MediaType.APPLICATION_JSON)
				.content(decisionRequest(itemId, "GO", 50_000, true, false, false, false)))
			.andExpect(status().isCreated())
			.andReturn()
			.getResponse()
			.getContentAsString();
		String decisionId = objectMapper.readTree(body).get("decisionId").asText();

		mockMvc.perform(patch(DECISIONS_PATH + "/{decisionId}/result", decisionId)
				.header(USER_ID_HEADER, userId)
				.contentType(MediaType.APPLICATION_JSON)
				.content("""
				{
					"result": "GO",
					"finalPrice": 50000,
					"selfCheckAnswers": [
						{"questionCode": "NEED", "answerBoolean": true},
						{"questionCode": "BUDGET", "answerBoolean": false},
						{"questionCode": "UNKNOWN", "answerBoolean": false},
						{"questionCode": "DELAY", "answerBoolean": false}
					]
				}
				"""))
			.andExpect(status().isBadRequest())
			.andExpect(jsonPath("$.code").value("BAD_REQUEST"));
	}

	@Test
	void blocksNonSavedItemDecision() throws Exception {
		UUID userId = createReadyUser();
		insertBudgetCycle(userId, YearMonth.now(SEOUL_ZONE).toString(), 500_000, 0);
		UUID itemId = insertSavedItem(userId, "Already decided target", "DIGITAL", "GO", 100_000);

		mockMvc.perform(post(DECISIONS_PATH)
				.header(USER_ID_HEADER, userId)
				.contentType(MediaType.APPLICATION_JSON)
				.content(decisionRequest(itemId, "GO", 100_000, false, false, false, false)))
			.andExpect(status().isConflict())
			.andExpect(jsonPath("$.code").value("CONFLICT"));
	}

	private String decisionRequest(UUID itemId, String result, Integer finalPrice, boolean first, boolean second, boolean third, boolean fourth) {
		String finalPriceField = finalPrice == null ? "" : "\"finalPrice\": %d,".formatted(finalPrice);
		return """
			{
				"itemId": "%s",
				"result": "%s",
				%s
				"selfCheckAnswers": [
					{"questionCode": "NEED", "answerBoolean": %s},
					{"questionCode": "BUDGET", "answerBoolean": %s},
					{"questionCode": "ALTERNATIVE", "answerBoolean": %s},
					{"questionCode": "DELAY", "answerBoolean": %s}
				]
			}
			""".formatted(itemId, result, finalPriceField, first, second, third, fourth);
	}

	private UUID createReadyUser() {
		UUID userId = UUID.randomUUID();
		OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC);
		jdbcTemplate.update(
			"""
			insert into users (id, status, onboarding_status, created_at, updated_at)
			values (?, 'ACTIVE', 'COMPLETED', ?, ?)
			""",
			userId,
			now,
			now
		);
		jdbcTemplate.update(
			"""
			insert into user_profiles (user_id, nickname, mascot_name, timezone, created_at, updated_at)
			values (?, 'tester', '너굴', 'Asia/Seoul', ?, ?)
			""",
			userId,
			now,
			now
		);
		jdbcTemplate.update(
			"""
			insert into mascot_profiles (
				user_id, mascot_state, last_state_changed_at, updated_at
			)
			values (?, 'DEFAULT', ?, ?)
			""",
			userId,
			now,
			now
		);
		return userId;
	}

	private void insertBudgetCycle(UUID userId, String yearMonth, int monthlyBudgetAmount, int spentAmount) {
		OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC);
		jdbcTemplate.update(
			"""
			insert into budget_cycles (
				id, user_id, year_month, monthly_budget_amount, spent_amount,
				warning_threshold_rate, created_at, updated_at
			)
			values (?, ?, ?, ?, ?, 80.00, ?, ?)
			""",
			UUID.randomUUID(),
			userId,
			yearMonth,
			monthlyBudgetAmount,
			spentAmount,
			now,
			now
		);
	}

	private UUID insertSavedItem(UUID userId, String title, String category, String status, int listedPrice) {
		UUID itemId = UUID.randomUUID();
		OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC);
		jdbcTemplate.update(
			"""
			insert into saved_items (
				id, user_id, input_source, title, listed_price, currency_code,
				category, category_locked_by_user, status, created_at, updated_at
			)
			values (?, ?, 'DIRECT_INPUT', ?, ?, 'KRW', ?, false, ?, ?, ?)
			""",
			itemId,
			userId,
			title,
			listedPrice,
			category,
			status,
			now,
			now
		);
		return itemId;
	}

	private void insertPreviousGoDecision(UUID userId, String title, String category, int finalPrice) {
		UUID itemId = insertSavedItem(userId, title, category, "GO", finalPrice);
		OffsetDateTime now = currentKstMonthFixtureTime();
		jdbcTemplate.update(
			"""
			insert into purchase_decisions (
				id, user_id, item_id, result, final_price, rationality_result,
				self_check_yes_count, decided_at, created_at, updated_at
			)
			values (?, ?, ?, 'GO', ?, 'RATIONAL', 0, ?, ?, ?)
			""",
			UUID.randomUUID(),
			userId,
			itemId,
			finalPrice,
			now,
			now,
			now
		);
	}

	private OffsetDateTime currentKstMonthFixtureTime() {
		return YearMonth.now(SEOUL_ZONE)
			.atDay(1)
			.atStartOfDay(SEOUL_ZONE)
			.plusHours(1)
			.toOffsetDateTime()
			.withOffsetSameInstant(ZoneOffset.UTC);
	}

	private String queryString(String sql, Object... args) {
		return jdbcTemplate.queryForObject(sql, String.class, args);
	}

	private Integer queryInteger(String sql, Object... args) {
		return jdbcTemplate.queryForObject(sql, Integer.class, args);
	}
}
