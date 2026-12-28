package com.sagongsa.backend.domain.budget;

import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface BudgetCycleRepository extends JpaRepository<BudgetCycle, UUID> {

	Optional<BudgetCycle> findByUserIdAndYearMonth(UUID userId, String yearMonth);

	// 월 한도 수정은 구매 결정이 기록한 spent_amount와 홈 말풍선 상태를 덮어쓰지 않는다.
	@Modifying
	@Query(value = """
		insert into budget_cycles (
			id, user_id, year_month, monthly_budget_amount, spent_amount,
			warning_threshold_rate, created_at, updated_at
		) values (:id, :userId, :yearMonth, :amount, 0, 80.00, now(), now())
		on conflict (user_id, year_month) do update
		set monthly_budget_amount = excluded.monthly_budget_amount, updated_at = now()
		""", nativeQuery = true)
	void upsertMonthlyBudget(@Param("id") UUID id, @Param("userId") UUID userId,
		@Param("yearMonth") String yearMonth, @Param("amount") int amount);

	@Query("SELECT b.yearMonth FROM BudgetCycle b WHERE b.user.id = :userId ORDER BY b.yearMonth DESC")
	List<String> findYearMonthsByUserId(@Param("userId") UUID userId);

	@Modifying
	@Query("DELETE FROM BudgetCycle b WHERE b.user.id = :userId")
	void deleteByUserId(@Param("userId") UUID userId);
}
