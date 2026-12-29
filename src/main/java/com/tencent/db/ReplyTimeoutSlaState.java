package com.tencent.db;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 回复超时 SLA 持久化根对象（{@code data/reply-timeout-sla/{corpid}_sla.json}）。
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public class ReplyTimeoutSlaState {

    public Map<String, ReplyTimeoutSlaRoom> rooms = new LinkedHashMap<>();
}
