package com.tencent.controller;

import com.tencent.dto.CreateUserRequest;
import com.tencent.dto.QaConfigView;
import com.tencent.dto.QaEntryRequest;
import com.tencent.dto.QaTeamProfile;
import com.tencent.dto.QaTestRequest;
import com.tencent.dto.ResetPasswordRequest;
import com.tencent.dto.UpdateUserRequest;
import com.tencent.dto.WeWorkConfigOpsUpdateRequest;
import com.tencent.entity.BranchCompany;
import com.tencent.entity.TeamDigestRecipient;
import com.tencent.entity.WeWorkConfig;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;

/**
 * 法智汇 B 端新前端的通用代理入口（{@code /api/proxy/**}）。
 *
 * <p>由 {@link com.tencent.filter.IntegrationKeyFilter} 按 {@code X-Integration-Key} 鉴权，
 * 并注入系统超管到 SecurityContext；本 Controller 直接复用现有 Controller 的方法，
 * 使各模块接口口径与旧后台完全一致，零逻辑重复。权限边界由法智汇侧控制
 *（读接口按菜单角色，写接口仅 SUPER_ADMIN）。</p>
 *
 * <p>路径约定：{@code /api/proxy/<原接口去掉 /api 前缀>}，例如
 * {@code /api/proxy/wework/config/list} 对应旧后台 {@code /api/wework/config/list}。</p>
 */
@Slf4j
@RestController
@RequestMapping("/api/proxy")
@RequiredArgsConstructor
@ConditionalOnProperty(prefix = "wework.finance.archive-db", name = "enabled", havingValue = "true")
public class ProxyController {

    private final ChatArchiveController chatArchiveController;
    private final WeWorkConfigController weWorkConfigController;
    private final BranchCompanyController branchCompanyController;
    private final AuthController authController;
    private final SensitiveWordController sensitiveWordController;
    private final GroupMonitorController groupMonitorController;
    private final NotifyRecordController notifyRecordController;
    private final QaController qaController;
    private final TeamDigestController teamDigestController;
    private final TeamDigestViewController teamDigestViewController;
    private final ObjectProvider<DocReviewController> docReviewControllerProvider;

    // ===== 会话查询 =====

    @GetMapping("/archive/messages")
    public ResponseEntity<Map<String, Object>> messages(
            @RequestParam(required = false) String corpidKey,
            @RequestParam(required = false) String roomid,
            @RequestParam(required = false) String groupName,
            @RequestParam(required = false) String keyword,
            @RequestParam(required = false) String branchId,
            @RequestParam(required = false) LocalDate startDate,
            @RequestParam(required = false) LocalDate endDate,
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "20") int pageSize) {
        return chatArchiveController.query(corpidKey, roomid, groupName, keyword, branchId,
                startDate, endDate, page, pageSize);
    }

    @GetMapping("/archive/group-stats")
    public ResponseEntity<Map<String, Object>> groupStats(
            @RequestParam(required = false) String corpidKey,
            @RequestParam(required = false) String roomid,
            @RequestParam(required = false) String groupName,
            @RequestParam(required = false) String keyword,
            @RequestParam(required = false) String branchId,
            @RequestParam(required = false) LocalDate startDate,
            @RequestParam(required = false) LocalDate endDate) {
        return chatArchiveController.groupStats(corpidKey, roomid, groupName, keyword, branchId,
                startDate, endDate);
    }

    @GetMapping("/archive/export")
    public ResponseEntity<byte[]> archiveExport(
            @RequestParam(required = false) String corpidKey,
            @RequestParam(required = false) String roomid,
            @RequestParam(required = false) String groupName,
            @RequestParam(required = false) String keyword,
            @RequestParam(required = false) String branchId,
            @RequestParam(required = false) LocalDate startDate,
            @RequestParam(required = false) LocalDate endDate,
            @RequestParam(defaultValue = "10000") int maxRows) {
        return chatArchiveController.export(corpidKey, roomid, groupName, keyword, branchId,
                startDate, endDate, maxRows);
    }

    // ===== 企业配置 =====

    @GetMapping("/wework/config/list")
    public ResponseEntity<Map<String, Object>> configList(@RequestParam(required = false) String branchId) {
        return weWorkConfigController.getAllConfigs(branchId);
    }

    @GetMapping("/wework/config/enabled")
    public ResponseEntity<Map<String, Object>> configEnabled() {
        return weWorkConfigController.getEnabledConfigs();
    }

    @GetMapping("/wework/config/stats")
    public ResponseEntity<Map<String, Object>> configStats(@RequestParam(required = false) String branchId) {
        return weWorkConfigController.getStats(branchId);
    }

    @GetMapping("/wework/config/{id}")
    public ResponseEntity<Map<String, Object>> configGet(@PathVariable String id) {
        return weWorkConfigController.getConfigById(id);
    }

    @PostMapping("/wework/config/add")
    public ResponseEntity<Map<String, Object>> configAdd(@RequestBody WeWorkConfig config) {
        return weWorkConfigController.addConfig(config);
    }

    @PutMapping("/wework/config/{id}")
    public ResponseEntity<Map<String, Object>> configUpdate(@PathVariable String id, @RequestBody WeWorkConfig config) {
        return weWorkConfigController.updateConfig(id, config);
    }

    @PutMapping("/wework/config/{id}/ops")
    public ResponseEntity<Map<String, Object>> configOpsUpdate(@PathVariable String id,
                                                               @RequestBody WeWorkConfigOpsUpdateRequest body) {
        return weWorkConfigController.updateConfigOps(id, body);
    }

    @PutMapping("/wework/config/{id}/toggle")
    public ResponseEntity<Map<String, Object>> configToggle(@PathVariable String id, @RequestParam boolean enabled) {
        return weWorkConfigController.toggleConfig(id, enabled);
    }

    @DeleteMapping("/wework/config/{id}")
    public ResponseEntity<Map<String, Object>> configDelete(@PathVariable String id) {
        return weWorkConfigController.deleteConfig(id);
    }

    // ===== 分公司主体 =====

    @GetMapping("/branches/list")
    public ResponseEntity<Map<String, Object>> branchList() {
        return branchCompanyController.list();
    }

    @GetMapping("/branches/{id}")
    public ResponseEntity<Map<String, Object>> branchGet(@PathVariable String id) {
        return branchCompanyController.getById(id);
    }

    @PostMapping("/branches/add")
    public ResponseEntity<Map<String, Object>> branchAdd(@RequestBody BranchCompany body) {
        return branchCompanyController.add(body);
    }

    @PutMapping("/branches/{id}")
    public ResponseEntity<Map<String, Object>> branchUpdate(@PathVariable String id, @RequestBody BranchCompany body) {
        return branchCompanyController.update(id, body);
    }

    @DeleteMapping("/branches/{id}")
    public ResponseEntity<Map<String, Object>> branchDelete(@PathVariable String id) {
        return branchCompanyController.delete(id);
    }

    // ===== 账号维护 =====

    @GetMapping("/auth/users")
    public Map<String, Object> userList() {
        return authController.listUsers();
    }

    @PostMapping("/auth/users")
    public Map<String, Object> userCreate(@RequestBody CreateUserRequest req) {
        return authController.createUser(req);
    }

    @PutMapping("/auth/users/{id}")
    public Map<String, Object> userUpdate(@PathVariable String id, @RequestBody UpdateUserRequest req) {
        return authController.updateUser(id, req);
    }

    @PutMapping("/auth/users/{id}/enable")
    public Map<String, Object> userEnable(@PathVariable String id, @RequestParam boolean enabled) {
        return authController.setEnabled(id, enabled);
    }

    @PutMapping("/auth/users/{id}/password")
    public Map<String, Object> userPassword(@PathVariable String id, @RequestBody ResetPasswordRequest req) {
        return authController.resetPassword(id, req);
    }

    @DeleteMapping("/auth/users/{id}")
    public Map<String, Object> userDelete(@PathVariable String id) {
        return authController.deleteUser(id);
    }

    // ===== 敏感词 / 无效消息规则 =====

    @GetMapping("/wework/sensitive-words/list")
    public Map<String, Object> sensitiveWordsList() {
        return sensitiveWordController.list();
    }

    @GetMapping("/wework/sensitive-words/config")
    public Map<String, Object> sensitiveWordsConfig() {
        return sensitiveWordController.config();
    }

    @PostMapping("/wework/sensitive-words/batch-add")
    public Map<String, Object> sensitiveWordsAdd(@RequestBody Map<String, List<String>> request) {
        return sensitiveWordController.addBatch(request);
    }

    @PostMapping("/wework/sensitive-words/delete")
    public Map<String, Object> sensitiveWordsDelete(@RequestBody Map<String, String> request) {
        return sensitiveWordController.delete(request);
    }

    @PostMapping("/wework/sensitive-words/remove-batch")
    public Map<String, Object> sensitiveWordsRemoveBatch(@RequestBody List<String> words) {
        return sensitiveWordController.removeBatch(words);
    }

    @PostMapping("/wework/sensitive-words/clear")
    public Map<String, Object> sensitiveWordsClear() {
        return sensitiveWordController.clear();
    }

    // ===== 客户群监控 =====

    @GetMapping("/group-monitor/groups")
    public ResponseEntity<Map<String, Object>> monitorGroups(
            @RequestParam(required = false) String corpidKey,
            @RequestParam(required = false) String name,
            @RequestParam(required = false) String owner,
            @RequestParam(required = false) String branchId,
            @RequestParam(required = false) LocalDate createStart,
            @RequestParam(required = false) LocalDate createEnd,
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "20") int pageSize) {
        return groupMonitorController.queryGroups(corpidKey, name, owner, branchId,
                createStart, createEnd, page, pageSize);
    }

    @GetMapping("/group-monitor/groups/{chatId}/members")
    public ResponseEntity<Map<String, Object>> monitorGroupMembers(@PathVariable String chatId) {
        return groupMonitorController.queryMembers(chatId);
    }

    @GetMapping("/group-monitor/accounts/{userId}/groups")
    public ResponseEntity<Map<String, Object>> monitorAccountGroups(@PathVariable String userId) {
        return groupMonitorController.queryGroupsByUser(userId);
    }

    @GetMapping("/group-monitor/stats")
    public ResponseEntity<Map<String, Object>> monitorStats(@RequestParam(required = false) String branchId) {
        return groupMonitorController.stats(branchId);
    }

    @PostMapping("/group-monitor/scan")
    public ResponseEntity<Map<String, Object>> monitorScan() {
        return groupMonitorController.scanNow();
    }

    // ===== 告警记录 =====

    @GetMapping("/notify-records")
    public ResponseEntity<Map<String, Object>> notifyRecords(
            @RequestParam(required = false) String corpid,
            @RequestParam(required = false) String recordType,
            @RequestParam(required = false) String keyword,
            @RequestParam(required = false) String branchId,
            @RequestParam(required = false) String replied,
            @RequestParam(required = false) LocalDate startDate,
            @RequestParam(required = false) LocalDate endDate,
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "20") int pageSize) {
        return notifyRecordController.query(corpid, recordType, keyword, branchId, replied,
                startDate, endDate, page, pageSize);
    }

    @GetMapping("/notify-records/export")
    public ResponseEntity<byte[]> notifyRecordsExport(
            @RequestParam(required = false) String corpid,
            @RequestParam(required = false) String recordType,
            @RequestParam(required = false) String keyword,
            @RequestParam(required = false) String branchId,
            @RequestParam(required = false) String replied,
            @RequestParam(required = false) LocalDate startDate,
            @RequestParam(required = false) LocalDate endDate,
            @RequestParam(defaultValue = "10000") int maxRows) {
        return notifyRecordController.export(corpid, recordType, keyword, branchId, replied,
                startDate, endDate, maxRows);
    }

    @GetMapping("/notify-records/group-stats")
    public ResponseEntity<Map<String, Object>> notifyGroupStats(
            @RequestParam(required = false) String corpid,
            @RequestParam(required = false) String recordType,
            @RequestParam(required = false) String keyword,
            @RequestParam(required = false) String branchId,
            @RequestParam(required = false) String replied,
            @RequestParam(required = false) LocalDate startDate,
            @RequestParam(required = false) LocalDate endDate) {
        return notifyRecordController.groupStats(corpid, recordType, keyword, branchId, replied,
                startDate, endDate);
    }

    @GetMapping("/notify-records/group-stats/export")
    public ResponseEntity<byte[]> notifyGroupStatsExport(
            @RequestParam(required = false) String corpid,
            @RequestParam(required = false) String recordType,
            @RequestParam(required = false) String keyword,
            @RequestParam(required = false) String branchId,
            @RequestParam(required = false) String replied,
            @RequestParam(required = false) LocalDate startDate,
            @RequestParam(required = false) LocalDate endDate) {
        return notifyRecordController.groupStatsExport(corpid, recordType, keyword, branchId,
                replied, startDate, endDate);
    }

    // ===== 问答库 =====

    @GetMapping("/qa/entries")
    public Map<String, Object> qaEntries(
            @RequestParam(required = false) String corpid,
            @RequestParam(required = false) String branchId,
            @RequestParam(required = false) String scope,
            @RequestParam(required = false) String keyword,
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "20") int size) {
        return qaController.listEntries(corpid, branchId, scope, keyword, page, size);
    }

    @PostMapping("/qa/entries")
    public Map<String, Object> qaEntryCreate(@RequestBody QaEntryRequest req) {
        return qaController.createEntry(req);
    }

    @PutMapping("/qa/entries/{id}")
    public Map<String, Object> qaEntryUpdate(@PathVariable long id, @RequestBody QaEntryRequest req) {
        return qaController.updateEntry(id, req);
    }

    @DeleteMapping("/qa/entries/{id}")
    public Map<String, Object> qaEntryDelete(@PathVariable long id) {
        return qaController.deleteEntry(id);
    }

    @PostMapping("/qa/entries/{id}/toggle")
    public Map<String, Object> qaEntryToggle(@PathVariable long id, @RequestParam boolean enabled) {
        return qaController.toggleEntry(id, enabled);
    }

    @PostMapping("/qa/entries/test")
    public Map<String, Object> qaEntryTest(@RequestBody QaTestRequest req) {
        return qaController.testRoute(req);
    }

    @GetMapping("/qa/team-profiles")
    public Map<String, Object> qaTeamProfiles(@RequestParam String corpid) {
        return qaController.listTeamProfiles(corpid);
    }

    @PostMapping("/qa/team-profiles")
    public Map<String, Object> qaTeamProfileSave(@RequestBody QaTeamProfile req) {
        return qaController.saveTeamProfile(req);
    }

    @DeleteMapping("/qa/team-profiles/{id}")
    public Map<String, Object> qaTeamProfileDelete(@PathVariable long id) {
        return qaController.deleteTeamProfile(id);
    }

    @GetMapping("/qa/config")
    public Map<String, Object> qaConfigGet(@RequestParam String corpid) {
        return qaController.getConfig(corpid);
    }

    @PutMapping("/qa/config")
    public Map<String, Object> qaConfigSave(@RequestBody QaConfigView req) {
        return qaController.saveConfig(req);
    }

    @GetMapping("/qa/logs")
    public Map<String, Object> qaLogs(
            @RequestParam(required = false) String branchId,
            @RequestParam(required = false) String corpid,
            @RequestParam(required = false) String layer,
            @RequestParam(required = false) String start,
            @RequestParam(required = false) String end,
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "20") int size) {
        return qaController.listLogs(branchId, corpid, layer, start, end, page, size);
    }

    @PostMapping("/qa/backfill")
    public Map<String, Object> qaBackfill(@RequestParam String corpid,
                                          @RequestParam(defaultValue = "15") int days,
                                          @RequestParam(defaultValue = "true") boolean dryRun) {
        return qaController.backfill(corpid, days, dryRun);
    }

    // ===== 文书助手 =====

    @GetMapping("/doc/review/cases")
    public ResponseEntity<Map<String, Object>> docCases(
            @RequestParam String corpid,
            @RequestParam(required = false) String status,
            @RequestParam(defaultValue = "100") int limit) {
        return requireDocReview().list(corpid, status, limit);
    }

    @GetMapping("/doc/review/cases/{id}")
    public ResponseEntity<Map<String, Object>> docCaseDetail(@PathVariable long id) {
        return requireDocReview().detail(id);
    }

    @PutMapping("/doc/review/cases/{id}/draft")
    public ResponseEntity<Map<String, Object>> docCaseDraft(@PathVariable long id,
                                                            @RequestBody Map<String, Object> req) {
        return requireDocReview().saveDraft(id, req);
    }

    @PostMapping("/doc/review/cases/{id}/approve")
    public ResponseEntity<Map<String, Object>> docCaseApprove(@PathVariable long id) {
        return requireDocReview().approve(id);
    }

    @PostMapping("/doc/review/cases/{id}/reject")
    public ResponseEntity<Map<String, Object>> docCaseReject(@PathVariable long id,
                                                             @RequestBody Map<String, Object> req) {
        return requireDocReview().reject(id, req);
    }

    @GetMapping("/doc/review/cases/{id}/events")
    public ResponseEntity<Map<String, Object>> docCaseEvents(@PathVariable long id) {
        return requireDocReview().events(id);
    }

    private DocReviewController requireDocReview() {
        DocReviewController c = docReviewControllerProvider.getIfAvailable();
        if (c == null) {
            throw new IllegalStateException("文书助手未启用（wework.doc.review-enabled）");
        }
        return c;
    }

    // ===== 团队榜单 / 播报 =====

    @GetMapping("/team-digest/branches")
    public Map<String, Object> digestBranches() {
        return teamDigestController.branches();
    }

    @GetMapping("/team-digest/enterprises")
    public Map<String, Object> digestEnterprises(@RequestParam(required = false) String branchId) {
        return teamDigestController.enterprises(branchId);
    }

    @GetMapping("/team-digest/config")
    public Map<String, Object> digestConfig(@RequestParam(required = false) String branchId,
                                            @RequestParam(required = false) String corpid) {
        return teamDigestController.getConfig(branchId, corpid);
    }

    @PostMapping("/team-digest/recipients")
    public Map<String, Object> digestRecipients(@RequestParam String corpid,
                                                @RequestBody List<TeamDigestRecipient> recipients) {
        return teamDigestController.saveRecipients(corpid, recipients);
    }

    @PostMapping("/team-digest/credential")
    public Map<String, Object> digestCredential(@RequestParam(required = false) String branchId,
                                                @RequestParam String corpid,
                                                @RequestParam(required = false) String digestAgentId,
                                                @RequestParam(required = false) String digestSecret) {
        return teamDigestController.saveCredential(branchId, corpid, digestAgentId, digestSecret);
    }

    @PostMapping("/team-digest/send-now")
    public Map<String, Object> digestSendNow(@RequestParam String corpid,
                                             @RequestParam(required = false) LocalDate from,
                                             @RequestParam(required = false) LocalDate to,
                                             @RequestParam(required = false, defaultValue = "手动播报") String label) {
        return teamDigestController.sendNow(corpid, from, to, label);
    }

    @GetMapping("/team-digest/preview")
    public Map<String, Object> digestPreview(@RequestParam(required = false) LocalDate from,
                                             @RequestParam(required = false) LocalDate to,
                                             @RequestParam(required = false) String corpid) {
        return teamDigestController.preview(from, to, corpid);
    }

    @GetMapping("/digest-api/oauth-url")
    public ResponseEntity<Map<String, Object>> digestOAuthUrl(
            @RequestParam(required = false) String corp,
            @RequestParam(required = false) String redirect,
            @RequestParam(required = false) String s) {
        return teamDigestViewController.oauthUrl(corp, redirect, s);
    }

    @GetMapping("/digest-api/view")
    public ResponseEntity<Map<String, Object>> digestView(
            @RequestParam(required = false) String corp,
            @RequestParam(required = false) String s,
            @RequestParam(required = false) String type,
            @RequestParam(required = false) String code,
            @RequestParam(required = false) String state,
            @RequestParam(required = false) String session) {
        return teamDigestViewController.view(corp, s, type, code, state, session);
    }

    @GetMapping("/digest-api/detail")
    public ResponseEntity<Map<String, Object>> digestDetail(
            @RequestParam(required = false) String corp,
            @RequestParam(required = false) String s,
            @RequestParam(required = false) String type,
            @RequestParam(required = false) String owner,
            @RequestParam(required = false) String roomId,
            @RequestParam(required = false) String userid) {
        return teamDigestViewController.detail(corp, s, type, owner, roomId, userid);
    }
}
