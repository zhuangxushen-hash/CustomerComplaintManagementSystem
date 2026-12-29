package com.tencent.schedule;

import com.tencent.config.TeamDigestProperties;
import com.tencent.service.HolidayService;
import com.tencent.service.TeamDigestService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.YearMonth;
import java.time.temporal.TemporalAdjusters;
import java.util.List;

/**
 * 团队负责人播报定时任务：日报（工作日多档）+ 周报 + 月报。
 *
 * <p>日报：每分钟第 5 秒检查一次，命中配置的播报小时（默认 9/11/13/15/17/19）且为工作日时，
 * 播报当天 00:00 至当前的数据；若当天是「节后第一个工作日」，当天首个播报点（9 点）只发一篇
 * 整个假期的汇总（窗口＝假期开始 → 当天 09:00，含当天上午），不再另发当天工作日播报；
 * 后续播报档（11/13/15/17/19 点）照常发当天工作日播报。</p>
 *
 * <p>周报：每周一 09:00 发上周一 ~ 周日（完整自然周）；遇非工作日顺延到下一个工作日 09:00
 * （与当天的假期汇总/日报各自独立发送）。月报：每月 1 号 09:00 发上月 1 号 ~ 月末；
 * 同样遇非工作日顺延到下一个工作日 09:00。</p>
 *
 * <p>用「分钟级检查 + 小时集合」而不是固定多个 cron，是为了让小时清单可配、且节后补发
 * 只需一套逻辑。同一小时内只发一次（by {@link #lastFiredSlot} 去重），重启后同小时不重复发。</p>
 *
 * <p>每日滚动快照：默认凌晨 01:00 生成「本周/本月截止昨天」的周报与月报快照，仅落盘供固定链接查看，
 * 不推企微消息；周一 / 每月 1 号沿用上周整周 / 上月整月兜底。不受工作日限制。</p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class TeamDigestScheduler {

    private final TeamDigestProperties props;
    private final HolidayService holidayService;
    private final TeamDigestService digestService;

    /** 日报已发过的小时槽（yyyy-MM-dd-HH），进程内去重 */
    private volatile String lastFiredSlot;
    /** 周报已发过的名义发送日（应发周一），进程内去重 */
    private volatile LocalDate lastWeeklySent;
    /** 月报已发过的名义发送日（当月 1 号），进程内去重 */
    private volatile LocalDate lastMonthlySent;
    /** 每日滚动快照已生成日，进程内去重 */
    private volatile LocalDate lastRollingDate;

    /**
     * 每日滚动快照：凌晨生成周报（本周一~昨天）与月报（本月 1 号~昨天）两份快照，不推消息。
     * 周一沿用上周整周、1 号沿用上月整月作为兜底窗口。
     */
    @Scheduled(cron = "5 * * * * *")
    public void rollingTick() {
        if (!props.isEnabled() || !props.isRollingSnapshotEnabled()) {
            return;
        }
        LocalDateTime now = LocalDateTime.now();
        if (now.getHour() != props.getRollingSnapshotHour()) {
            return;
        }
        LocalDate today = now.toLocalDate();
        if (today.equals(lastRollingDate)) {
            return;
        }
        lastRollingDate = today;
        try {
            LocalDate weekFrom, weekTo;
            if (today.getDayOfWeek() == DayOfWeek.MONDAY) {
                LocalDate lastMonday = today.minusWeeks(1);
                weekFrom = lastMonday;
                weekTo = lastMonday.plusDays(6);
            } else {
                weekFrom = today.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY));
                weekTo = today.minusDays(1);
            }
            digestService.saveOnly(weekFrom, weekTo, "周报");

            LocalDate monthFrom, monthTo;
            if (today.getDayOfMonth() == 1) {
                YearMonth prev = YearMonth.from(today).minusMonths(1);
                monthFrom = prev.atDay(1);
                monthTo = prev.atEndOfMonth();
            } else {
                monthFrom = today.withDayOfMonth(1);
                monthTo = today.minusDays(1);
            }
            digestService.saveOnly(monthFrom, monthTo, "月报");
            log.info("[团队播报] 每日滚动快照完成 today={} 周报 {} ~ {} 月报 {} ~ {}",
                    today, weekFrom, weekTo, monthFrom, monthTo);
        } catch (Exception e) {
            log.error("[团队播报] 每日滚动快照执行异常 today={}", today, e);
        }
    }

    @Scheduled(cron = "5 * * * * *")
    public void tick() {
        if (!props.isEnabled()) {
            return;
        }
        LocalDateTime now = LocalDateTime.now();
        LocalDate today = now.toLocalDate();
        int hour = now.getHour();
        if (!holidayService.isWorkday(today)) {
            log.debug("[团队播报] {} 非工作日，跳过", today);
            return;
        }
        runDailyIfDue(today, hour, now);
        runWeeklyIfDue(today, hour, now);
        runMonthlyIfDue(today, hour, now);
    }

    private void runDailyIfDue(LocalDate today, int hour, LocalDateTime now) {
        List<Integer> hours = props.getHours();
        if (hours == null || hours.isEmpty() || !hours.contains(hour)) {
            return;
        }
        String slot = today + "-" + hour;
        if (slot.equals(lastFiredSlot)) {
            return;
        }
        lastFiredSlot = slot;

        try {
            int firstHour = hours.stream().mapToInt(Integer::intValue).min().orElse(hour);
            boolean firstSlotAfterHoliday = hour == firstHour && holidayService.isFirstWorkdayAfterHoliday(today);
            HolidayService.DateRange holidayRange = firstSlotAfterHoliday ? holidayService.lastHolidayRange(today) : null;

            if (holidayRange != null) {
                // 节后首日 9 点：只发整个假期的汇总，窗口延伸到当天（含当天上午 00:00→当前）
                log.info("[团队播报] 节后首日，发假期汇总 {} ~ {}（含当天上午），本档不再发工作日播报",
                        holidayRange.from(), today);
                digestService.runAndSend(holidayRange.from(), today, "假期汇总", now);
            } else {
                // 普通工作日 / 节后首日的后续档：当天播报 00:00 → 当前
                digestService.runAndSend(today, today, "工作日播报", now);
            }
        } catch (Exception e) {
            log.error("[团队播报] 播报执行异常 slot={}", slot, e);
        }
    }

    /** 周报：周一发上周一~周日；周一为非工作日则顺延到下一个工作日同小时，只补最近一期。 */
    private void runWeeklyIfDue(LocalDate today, int hour, LocalDateTime now) {
        if (!props.isWeeklyEnabled() || hour != props.getWeeklyHour()) {
            return;
        }
        LocalDate monday = today.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY));
        if (monday.equals(lastWeeklySent)) {
            return;
        }
        // 今天是周一，或周一之后一直休息到今天（今天即顺延后的首个工作日）
        boolean due = monday.equals(today) || allRestDays(monday, today.minusDays(1));
        if (!due) {
            return;
        }
        LocalDate from = monday.minusWeeks(1);
        LocalDate to = monday.minusDays(1);
        lastWeeklySent = monday;
        try {
            log.info("[团队播报] 周报触发（应发周一 {}，实际 {}）窗口 {} ~ {}", monday, today, from, to);
            digestService.runAndSend(from, to, "周报", now);
        } catch (Exception e) {
            log.error("[团队播报] 周报执行异常 scheduledMonday={}", monday, e);
        }
    }

    /** 月报：每月 1 号发上月整月；1 号起非工作日则顺延到当月首个工作日同小时。 */
    private void runMonthlyIfDue(LocalDate today, int hour, LocalDateTime now) {
        if (!props.isMonthlyEnabled() || hour != props.getMonthlyHour()) {
            return;
        }
        LocalDate first = today.withDayOfMonth(1);
        if (first.equals(lastMonthlySent)) {
            return;
        }
        boolean due = first.equals(today) || allRestDays(first, today.minusDays(1));
        if (!due) {
            return;
        }
        YearMonth prev = YearMonth.from(today).minusMonths(1);
        LocalDate from = prev.atDay(1);
        LocalDate to = prev.atEndOfMonth();
        lastMonthlySent = first;
        try {
            log.info("[团队播报] 月报触发（应发 {}，实际 {}）窗口 {} ~ {}", first, today, from, to);
            digestService.runAndSend(from, to, "月报", now);
        } catch (Exception e) {
            log.error("[团队播报] 月报执行异常 scheduledFirst={}", first, e);
        }
    }

    /** 区间内是否全部为非工作日（含首尾）；start > end 时返回 true。 */
    private boolean allRestDays(LocalDate start, LocalDate endInclusive) {
        for (LocalDate d = start; !d.isAfter(endInclusive); d = d.plusDays(1)) {
            if (holidayService.isWorkday(d)) {
                return false;
            }
        }
        return true;
    }
}
