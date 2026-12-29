package com.tencent.controller;

import com.tencent.entity.SysUser;
import com.tencent.security.SecurityContext;
import com.tencent.service.WeWorkConfigService;
import com.tencent.service.doc.DocCaseService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/**
 * 律师端分公司数据权限校验。
 *
 * <p>核心要求：普通律师只能看自己分公司的案件；超管全通；未登录一律拒绝。</p>
 */
class DocReviewControllerPermissionTest {

    private WeWorkConfigService configService;
    private DocReviewController controller;

    @BeforeEach
    void setUp() {
        configService = mock(WeWorkConfigService.class);
        DocCaseService caseService = mock(DocCaseService.class);
        when(caseService.available()).thenReturn(true);
        controller = new DocReviewController(caseService, configService);

        // 示例乙 corpid → n2iwew，示例丙 corpid → renu25
        when(configService.findBranchIdByCorpid("ww_gk")).thenReturn("n2iwew");
        when(configService.findBranchIdByCorpid("ww_ha")).thenReturn("renu25");
        when(configService.findBranchIdByCorpid("ww_unknown")).thenReturn(null);
    }

    @AfterEach
    void tearDown() {
        SecurityContext.clear();
    }

    private SysUser user(String role, List<String> branchIds) {
        SysUser u = new SysUser();
        u.setUsername("tester");
        u.setRole(role);
        u.setBranchIds(branchIds);
        return u;
    }

    @Test
    void noLoginIsRejected() {
        SecurityContext.clear();
        assertFalse(controller.canAccess("ww_gk"), "未登录必须拒绝");
    }

    @Test
    void superAdminCanAccessAnyBranch() {
        SecurityContext.set(user("SUPER_ADMIN", List.of()));
        assertTrue(controller.canAccess("ww_gk"));
        assertTrue(controller.canAccess("ww_ha"));
        assertTrue(controller.canAccess("ww_unknown"), "超管不受分公司限制");
    }

    @Test
    void normalUserOnlyOwnBranch() {
        SecurityContext.set(user("LAWYER", List.of("n2iwew")));
        assertTrue(controller.canAccess("ww_gk"), "自己分公司应放行");
        assertFalse(controller.canAccess("ww_ha"), "他分公司必须拒绝");
    }

    @Test
    void unknownCorpidRejectedForNormalUser() {
        SecurityContext.set(user("LAWYER", List.of("n2iwew")));
        assertFalse(controller.canAccess("ww_unknown"), "未登记 corpid 不能放行");
    }

    @Test
    void emptyBranchIdsRejected() {
        SecurityContext.set(user("LAWYER", List.of()));
        assertFalse(controller.canAccess("ww_gk"));
    }
}
