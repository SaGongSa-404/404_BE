-- 단일 스냅샷. 사용자·상품별 값은 반환하지 않는다. 표본 0건과 판정 불가는 별도로 해석한다.
with cycles as (
    select b.id, b.spent_amount,
           coalesce(sum(d.final_price) filter (where d.result = 'GO'), 0) as expected,
           count(*) filter (where d.user_id <> b.user_id or (d.result = 'GO' and d.final_price is null)) as missing
    from public.budget_cycles b
    left join public.purchase_decisions d on d.budget_cycle_id = b.id
    group by b.id
), reminders as (
    select r.status, r.scheduled_for, d.result, u.status as user_status,
           coalesce(s.regret_reminder_enabled, true) as enabled, n.id as notification_id,
           r.user_id <> d.user_id or r.item_id is distinct from d.item_id as invalid_link
    from public.reminder_schedules r
    join public.purchase_decisions d on d.id = r.decision_id
    join public.users u on u.id = r.user_id
    left join public.user_notification_settings s on s.user_id = r.user_id
    left join public.notifications n on n.reminder_id = r.id and n.user_id = r.user_id
        and n.notification_type = 'REGRET_CHECK_READY' and n.decision_id = r.decision_id
    where r.reminder_type = 'REGRET_CHECK_7_DAYS'
)
select 'budget_spend' as rule, count(*) as samples,
       count(*) filter (where missing = 0 and spent_amount <> expected) as violations,
       count(*) filter (where missing > 0) as uncertain
from cycles
union all
select 'decision_budget', count(*), count(*) filter (where b.user_id <> d.user_id),
       count(*) filter (where b.id is null or (d.result = 'GO' and d.final_price is null))
from public.purchase_decisions d left join public.budget_cycles b on b.id = d.budget_cycle_id
union all
select 'item_result', count(*),
       count(*) filter (where i.status is distinct from d.result or i.user_id <> d.user_id), 0
from public.saved_items i full join public.purchase_decisions d on d.item_id = i.id
where d.id is not null or i.status in ('GO', 'STOP')
union all
select 'stop_schedule', count(*), count(*) filter (where result = 'STOP' and not invalid_link),
       count(*) filter (where invalid_link)
from reminders where status = 'SCHEDULED'
union all
select 'overdue_reminder', count(*), count(*) filter (where scheduled_for < now() - interval '10 minutes'), 0
from reminders
where status = 'SCHEDULED' and result = 'GO' and not invalid_link and user_status = 'ACTIVE' and enabled
union all
select 'sent_without_inapp', count(*), count(*) filter (where notification_id is null and not invalid_link),
       count(*) filter (where invalid_link)
from reminders where status = 'SENT'
union all
-- 현재 STOP이며 마지막 정정 뒤 생성된 후속 알림만 센다. 과거 변경 이력 전체를 복원하지 않는다.
select 'followup_after_stop', count(*),
       count(*) filter (where d.result = 'STOP' and n.created_at > d.changed_at),
       count(*) filter (where d.id is null or (d.result = 'STOP' and d.changed_at is null))
from public.notifications n left join public.purchase_decisions d
    on d.id = n.decision_id and d.user_id = n.user_id and d.item_id = n.item_id
where n.notification_type = 'REGRET_CHECK_FOLLOW_UP'
union all
select 'stalled_import', count(*), count(*) filter (where created_at < now() - interval '10 minutes'), 0
from public.shopping_import_jobs where status in ('PENDING', 'RUNNING');
