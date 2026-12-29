package com.tencent.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tencent.config.TeamDigestProperties;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.DayOfWeek;
import java.time.Duration;
import java.time.LocalDate;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 工作日 / 节假日判定。
 *
 * <p>数据源：timor.tech 免费节假日接口（带调休），type: 0=工作日 1=周末 2=节日 3=调休补班。
 * API 不可用时降级为「周一至周五算工作日、周六周日休」，不识别法定节假日与调休，
 * 但保证播报不因外部接口故障而中断。</p>
 *
 * <p>缓存：按自然日缓存类型，避免每个播报点都打 API。</p>
 */
@Slf4j
@Service
public class HolidayService {

    public enum DayType { WORKDAY, WEEKEND, HOLIDAY, MAKEUP_WORKDAY }

    private final TeamDigestProperties props;
    private final ObjectMapper objectMapper;
    private final HttpClient http;
    private final Map<LocalDate, DayType> cache = new ConcurrentHashMap<>();

    public HolidayService(TeamDigestProperties props, ObjectMapper objectMapper) {
        this.props = props;
        this.objectMapper = objectMapper;
        this.http = HttpClient.newBuilder()
                .connectTimeout(Duration.ofMillis(Math.max(1000, props.getHolidayApiTimeoutMs())))
                .build();
    }

    /** 是否工作日（0 工作日 / 3 调休补班 算工作日；1 周末 / 2 节日不算）。 */
    public boolean isWorkday(LocalDate date) {
        DayType t = resolve(date);
        return t == DayType.WORKDAY || t == DayType.MAKEUP_WORKDAY;
    }

    /** 是否休息日（周末或节日；调休补班不算）。 */
    public boolean isRestDay(LocalDate date) {
        return !isWorkday(date);
    }

    /**
     * 今天是否为「节后第一个工作日」：今天工作日，且昨天是休息日，且最近的连续休息里含「节日」(type=2)。
     * 普通周末不触发。
     */
    public boolean isFirstWorkdayAfterHoliday(LocalDate today) {
        if (!isWorkday(today)) {
            return false;
        }
        if (!isRestDay(today.minusDays(1))) {
            return false;
        }
        LocalDate cursor = today.minusDays(1);
        boolean hasHoliday = false;
        int guard = 0;
        while (guard++ < 15 && isRestDay(cursor)) {
            if (resolve(cursor) == DayType.HOLIDAY) {
                hasHoliday = true;
            }
            cursor = cursor.minusDays(1);
        }
        return hasHoliday;
    }

    /**
     * 取「刚刚过去的假期」区间：从 today 前一天往前，连续休息日的最早一天 → today 前一天。
     * 仅供 isFirstWorkdayAfterHoliday=true 时调用；找不到返回 null。
     */
    public DateRange lastHolidayRange(LocalDate today) {
        LocalDate end = today.minusDays(1);
        if (!isRestDay(end)) {
            return null;
        }
        LocalDate start = end;
        int guard = 0;
        LocalDate prev = start.minusDays(1);
        while (guard++ < 15 && isRestDay(prev)) {
            start = prev;
            prev = prev.minusDays(1);
        }
        return new DateRange(start, end);
    }

    public record DateRange(LocalDate from, LocalDate to) {}

    private DayType resolve(LocalDate date) {
        DayType cached = cache.get(date);
        if (cached != null) {
            return cached;
        }
        DayType resolved = fetch(date);
        if (cache.size() > Math.max(60, props.getHolidayCacheDays())) {
            cache.clear();
        }
        cache.put(date, resolved);
        return resolved;
    }

    private DayType fetch(LocalDate date) {
        String url = props.getHolidayApiUrl();
        if (url == null || url.isBlank()) {
            return weekdayFallback(date);
        }
        try {
            String target = url.endsWith("/") ? url + date : url + "/" + date;
            HttpRequest req = HttpRequest.newBuilder(URI.create(target))
                    .timeout(Duration.ofMillis(Math.max(1000, props.getHolidayApiTimeoutMs())))
                    .GET().build();
            HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() != 200) {
                return weekdayFallback(date);
            }
            JsonNode root = objectMapper.readTree(resp.body());
            if (root == null || root.path("code").asInt(-1) != 0) {
                return weekdayFallback(date);
            }
            int type = root.path("type").path("type").asInt(-1);
            return switch (type) {
                case 0 -> DayType.WORKDAY;
                case 1 -> DayType.WEEKEND;
                case 2 -> DayType.HOLIDAY;
                case 3 -> DayType.MAKEUP_WORKDAY;
                default -> weekdayFallback(date);
            };
        } catch (Exception e) {
            log.warn("[团队播报] 节假日 API 不可用，降级为周一至周五判断 date={}：{}", date, e.getMessage());
            return weekdayFallback(date);
        }
    }

    private DayType weekdayFallback(LocalDate date) {
        DayOfWeek dow = date.getDayOfWeek();
        return (dow == DayOfWeek.SATURDAY || dow == DayOfWeek.SUNDAY)
                ? DayType.WEEKEND : DayType.WORKDAY;
    }
}
