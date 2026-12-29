package com.tencent.service.qa;

import com.tencent.db.ContactDirectoryDbService;
import com.tencent.dto.QaConfigView;
import com.tencent.service.InvalidMsgEvaluator;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 客户 @ 机器人 → 自动回复。
 *
 * <p>触发条件（任一不满足即不回复，详见 {@code docs/qa-router-design.md} 4.2 节）：
 * <ol>
 *   <li>分公司已开总开关 + @ 触发开关</li>
 *   <li>消息是文本类、在客户群里、不是纯表情/无意义消息、msgid 非空</li>
 *   <li>文本里 @ 到了本群的机器人账号（按通讯录姓名做字符串匹配）</li>
 *   <li>该群群名能解析出来（发件箱靠群名定位）</li>
 *   <li>同群 5 分钟内没有回过同一句话（兜底话术也算，避免重复打扰）</li>
 * </ol></p>
 *
 * <p><b>为什么按姓名匹配：</b>会话存档的 @ 只有纯文本、没有 {@code at_list}，
 * 拿不到被 @ 的 userid，这是协议层的限制。</p>
 */
@Slf4j
@ConditionalOnBean(name = "archiveJdbcTemplate")
@Service
@RequiredArgsConstructor
public class QaMentionService {

    private static final Set<String> TEXTUAL_TYPES = Set.of("text", "markdown", "mixed");

    private final QaConfigService configService;
    private final QaAutoReplyService autoReplyService;
    private final BotExecutorRegistry executorRegistry;
    private final ContactDirectoryDbService contactDirectoryDbService;
    private final QaMentionDedupe dedupe;
    private final AfterSaleGuardService afterSaleGuard;

    /**
     * 处理一条来自客户的会话存档消息。任何异常都只记日志，绝不影响会话存档主流程。
     */
    public void onExternalMessage(String branchId, String corpid, String roomId,
            String msgType, String text, String msgid) {

        try {
            if (!StringUtils.hasText(corpid) || !StringUtils.hasText(roomId)
                    || !StringUtils.hasText(msgid) || !StringUtils.hasText(text)) {
                return;
            }
            if (!configService.mentionEnabledFor(branchId, corpid)) {
                return;   // 开关判断有 60 秒缓存，不会每条消息都查库
            }
            if (!TEXTUAL_TYPES.contains(msgType == null ? "" : msgType.trim())) {
                return;
            }
            if (InvalidMsgEvaluator.isInvalid(msgType, List.of(text), Set.of())) {
                return;   // 纯符号 / 纯表情 / 空内容
            }

            // 售后高风险（退款/投诉/解约）一律不自动回复，交给人工。
            // 放在去重之前：不能让一条被拦的消息把 5 分钟窗口烧掉，导致后面正常问题也发不出去。
            if (afterSaleGuard.shouldBlockReply(text)) {
                List<String> hits = afterSaleGuard.match(text);
                afterSaleGuard.recordShadow(branchId, corpid, roomId, msgid, "MENTION", hits, text, "QA_BLOCKED");
                log.info("[问答库] @ 命中售后高风险词 {}，本次不自动回复 corpid={} roomId={}", hits, corpid, roomId);
                return;
            }

            Set<String> executorUserIds = executorRegistry.resolve(corpid, roomId);
            if (executorUserIds.isEmpty()) {
                log.debug("[问答库] 未登记机器人账号，跳过 @ 判定 corpid={}", corpid);
                return;
            }

            List<String> names = resolveExecutorNames(corpid, executorUserIds);
            String hitName = QaMentionDetector.match(text, names);
            if (hitName == null) {
                return;   // 没 @ 到机器人，正常情况，不记日志避免噪音
            }

            if (!dedupe.tryAcquire(corpid, roomId, text)) {
                log.info("[问答库] @ 触发被同问题去重拦截（5 分钟内同一句话）corpid={} roomId={} 内容={}",
                        corpid, roomId, brief(text));
                return;
            }

            String groupName = resolveGroupName(corpid, roomId);
            if (!StringUtils.hasText(groupName)) {
                dedupe.release(corpid, roomId);
                log.info("[问答库] @ 命中但群名未解析，跳过 corpid={} roomId={}", corpid, roomId);
                return;
            }

            String template = resolveTemplate(branchId, corpid);
            log.info("[问答库] @ 命中机器人「{}」，提交自动回复 corpid={} roomId={} msgid={}",
                    hitName, corpid, roomId, msgid);

            autoReplyService.submitReply(autoReplyService.newMentionTask(
                    branchId, corpid, roomId, groupName, msgid, text, template));

        } catch (Exception e) {
            log.warn("[问答库] @ 触发处理异常（忽略，不影响存档）corpid={} roomId={}", corpid, roomId, e);
        }
    }

    /** 机器人账号在通讯录里的姓名。查不到姓名的账号无法参与 @ 匹配。 */
    private List<String> resolveExecutorNames(String corpid, Set<String> userIds) {
        List<String> names = new ArrayList<>();
        try {
            Map<String, ContactDirectoryDbService.UserRow> users =
                    contactDirectoryDbService.loadUsers(corpid, userIds);
            for (String uid : userIds) {
                ContactDirectoryDbService.UserRow row = users.get(uid);
                if (row != null && StringUtils.hasText(row.name())) {
                    names.add(row.name());
                }
            }
            if (names.isEmpty()) {
                log.debug("[问答库] 机器人账号在通讯录里查不到姓名 corpid={} ids={}", corpid, userIds);
            }
        } catch (Exception e) {
            log.warn("[问答库] 查询机器人账号姓名失败 corpid={}: {}", corpid, e.getMessage());
        }
        return names;
    }

    private String resolveGroupName(String corpid, String roomId) {
        try {
            Map<String, String> names = contactDirectoryDbService.loadGroupNames(corpid, List.of(roomId));
            return names == null ? null : names.get(roomId);
        } catch (Exception e) {
            return null;
        }
    }

    /** 降级话术：优先用分公司配置的兜底话术（不含占位符时），否则用内置默认。 */
    private String resolveTemplate(String branchId, String corpid) {
        QaConfigView conf = configService.getOrDefault(branchId, corpid);
        String content = conf.getFallbackContent();
        if (StringUtils.hasText(content) && !content.contains("{")) {
            return content;
        }
        return QaConfigService.DEFAULT_FALLBACK;
    }

    /** 日志里只打前 30 个字，避免把整段客户内容写进日志。 */
    private static String brief(String text) {
        if (text == null) {
            return "";
        }
        String t = text.replace('\n', ' ').trim();
        return t.length() <= 30 ? t : t.substring(0, 30) + "…";
    }
}
