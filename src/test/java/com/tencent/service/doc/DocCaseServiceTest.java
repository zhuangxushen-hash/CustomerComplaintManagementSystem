package com.tencent.service.doc;

import com.tencent.db.DocDbService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;

import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * 文书闭环业务规则验证（不依赖数据库，用 mock 数据层）。
 *
 * <p>覆盖三条关键规则：
 * ① 通过时 PDF 必须用<b>律师改后的正文</b>渲染，不能用事实卡重新生成；
 * ② 没有稿件不能通过；
 * ③ 未通过的案件不能下载。</p>
 */
class DocCaseServiceTest {

    private DocDbService db;
    private DocPdfService pdf;
    private DocTemplateService tpl;
    private DocCaseService service;

    @SuppressWarnings("unchecked")
    @BeforeEach
    void setUp() {
        db = mock(DocDbService.class);
        pdf = mock(DocPdfService.class);
        tpl = mock(DocTemplateService.class);
        ObjectProvider<DocDbService> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(db);
        service = new DocCaseService(provider, pdf, tpl);
        // 默认走降级路径（分公司未配模板），个别用例再单独打桩
        when(tpl.tenantMeta(anyString())).thenReturn(null);
        when(tpl.templateCss()).thenReturn("");
        // 反射设置 pdfDir，避免写入真实目录
        try {
            java.lang.reflect.Field f = DocCaseService.class.getDeclaredField("pdfDir");
            f.setAccessible(true);
            f.set(service, "target/test-doc-pdf");
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private Map<String, Object> caseMap(long id, String status) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", id);
        m.put("caseNo", "AL20261130-001");
        m.put("docType", "律师函");
        m.put("clientName", "王某某");
        m.put("status", status);
        return m;
    }

    private Map<String, Object> draftMap(long id, int version, String content) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", id);
        m.put("version", version);
        m.put("content", content);
        m.put("pdfPath", null);
        return m;
    }

    @Test
    void approveRendersLawyerEditedContentNotBrief() throws Exception {
        when(db.getCase(1L)).thenReturn(caseMap(1L, DocDbService.ST_PENDING));
        when(db.latestDraft(1L)).thenReturn(draftMap(9L, 2, "<h2>律师改过的正文</h2>"));
        when(pdf.render(anyString(), anyString(), anyString())).thenReturn(new byte[]{'%', 'P', 'D', 'F'});

        String fileName = service.approve(1L, "陈律师");

        // ① 必须用律师改后的正文渲染（第三参数是模板样式，空串表示未配模板）
        verify(pdf).render(eq("<h2>律师改过的正文</h2>"), eq("律师函"), eq(""));
        assertTrue(fileName.startsWith("AL20261130-001-v2"), "文件名应含案件号与版本：" + fileName);
        // 状态与审批记录要落库
        verify(db).approve(eq(1L), eq(9L), anyString(), eq("陈律师"));
    }

    @Test
    void approveFailsWhenNoDraft() {
        when(db.getCase(1L)).thenReturn(caseMap(1L, DocDbService.ST_PENDING));
        when(db.latestDraft(1L)).thenReturn(null);

        IllegalStateException e = assertThrows(IllegalStateException.class,
                () -> service.approve(1L, "陈律师"));
        assertTrue(e.getMessage().contains("没有可审定的稿件"));
        verify(db, never()).approve(anyLong(), anyLong(), anyString(), anyString());
    }

    @Test
    void downloadRejectedWhenNotApproved() {
        when(db.getCase(2L)).thenReturn(caseMap(2L, DocDbService.ST_PENDING));

        IllegalStateException e = assertThrows(IllegalStateException.class,
                () -> service.pdfForDownload(2L, "sales"));
        assertTrue(e.getMessage().contains("尚未通过审核"));
    }

    @Test
    void submitGeneratesFirstDraftWhenNone() {
        when(db.getCase(3L)).thenReturn(caseMap(3L, DocDbService.ST_DRAFT));
        when(db.latestDraft(3L)).thenReturn(null);
        when(db.submit(3L, "sales")).thenReturn(true);

        boolean ok = service.submit(3L, "sales");

        assertTrue(ok);
        // 提交时应自动落一版初稿，并记为 AI 生成
        verify(db).saveDraft(eq(3L), anyString(), eq("system"), eq(DocDbService.ACT_AI_DRAFTED));
        verify(db).submit(3L, "sales");
    }

    @Test
    void resubmitWithVarsRerendersBody() {
        Map<String, Object> c = new LinkedHashMap<>();
        c.put("id", 9L);
        c.put("status", DocDbService.ST_REJECTED);
        c.put("branchId", "ixlgg9");
        c.put("clientName", "李四光");
        c.put("briefJson", "{\"templateKey\":\"LETTER\",\"vars\":{\"opponentName\":\"张三\",\"amount\":\"1000\"}}");
        when(db.getCase(9L)).thenReturn(c);
        when(tpl.exists("LETTER")).thenReturn(true);
        when(tpl.render(eq("LETTER"), eq("ixlgg9"), anyMap(), anyString())).thenReturn("<p>新正文</p>");
        when(db.resubmit(9L, "sales")).thenReturn(true);

        Map<String, String> vars = new LinkedHashMap<>();
        vars.put("amount", "400000");
        assertTrue(service.resubmitWithVars(9L, "sales", vars));

        verify(tpl).render(eq("LETTER"), eq("ixlgg9"), argThat(m ->
                "400000".equals(m.get("amount")) && "张三".equals(m.get("opponentName"))
                        && "李四光".equals(m.get("clientName"))), anyString());
        verify(db).saveDraft(eq(9L), eq("<p>新正文</p>"), eq("sales"),
                eq(DocDbService.ACT_RESUBMITTED));
        verify(db).updateBrief(eq(9L), argThat(j -> j.contains("400000") && j.contains("templateKey")));
        verify(db).resubmit(9L, "sales");
    }

    @Test
    void resubmitWithVarsRejectsNonRejectedCase() {
        Map<String, Object> c = new LinkedHashMap<>();
        c.put("id", 10L);
        c.put("status", DocDbService.ST_PENDING);
        when(db.getCase(10L)).thenReturn(c);
        Map<String, String> vars = new LinkedHashMap<>();
        vars.put("amount", "1");
        assertFalse(service.resubmitWithVars(10L, "sales", vars));
        verify(db, never()).saveDraft(anyLong(), anyString(), anyString(), anyString());
    }

    @Test
    void submitDoesNotOverwriteExistingDraft() {
        when(db.getCase(4L)).thenReturn(caseMap(4L, DocDbService.ST_DRAFT));
        when(db.latestDraft(4L)).thenReturn(draftMap(1L, 1, "已有正文"));
        when(db.submit(4L, "sales")).thenReturn(true);

        service.submit(4L, "sales");

        verify(db, never()).saveDraft(anyLong(), anyString(), anyString(), anyString());
    }

    @Test
    void submitUsesTenantTemplateAndAllocatesSerial() {
        int year = java.time.LocalDate.now().getYear();
        Map<String, Object> c = caseMap(5L, DocDbService.ST_DRAFT);
        c.put("branchId", "n2iwew");
        c.put("briefJson", "{\"opponent\":\"李某\",\"amount\":\"380000\","
                + "\"facts\":\"2026年3月签订合同并交付货物\",\"days\":3,\"lawyer\":\"张三\"}");

        DocTemplateService.TenantMeta meta =
                new DocTemplateService.TenantMeta("广东示例乙律师事务所", "示例乙", "粤", "广东省司法厅");
        when(db.getCase(5L)).thenReturn(c);
        when(db.latestDraft(5L)).thenReturn(null);
        when(db.nextSerial("n2iwew", year)).thenReturn(7);
        when(tpl.tenantMeta("n2iwew")).thenReturn(meta);
        when(tpl.serialNo(meta, year, 7)).thenReturn("[2026]粤示例乙函字第007号");
        when(tpl.renderLetter(eq("n2iwew"), eq("[2026]粤示例乙函字第007号"), any()))
                .thenReturn("<p>rendered</p>");
        when(db.submit(5L, "sales")).thenReturn(true);

        assertTrue(service.submit(5L, "sales"));

        // 文号必须回写，且草稿内容是模板渲染结果
        verify(db).updateSerial(5L, 7, "[2026]粤示例乙函字第007号", year);
        verify(db).saveDraft(eq(5L), eq("<p>rendered</p>"), eq("system"), eq(DocDbService.ACT_AI_DRAFTED));

        // 传进模板的槽位值必须来自业务员填写的事实卡
        org.mockito.ArgumentCaptor<DocTemplateService.RenderInput> cap =
                org.mockito.ArgumentCaptor.forClass(DocTemplateService.RenderInput.class);
        verify(tpl).renderLetter(eq("n2iwew"), anyString(), cap.capture());
        assertEquals("李某", cap.getValue().opponent());
        assertEquals("380000", cap.getValue().amount());
        assertEquals(3, cap.getValue().days());
        assertEquals("张三", cap.getValue().lawyer());
        assertTrue(cap.getValue().facts().contains("交付货物"));
    }

    @Test
    void submitFallsBackWhenTenantNotConfigured() {
        Map<String, Object> c = caseMap(6L, DocDbService.ST_DRAFT);
        c.put("branchId", "unknown_branch");
        c.put("briefJson", "{\"facts\":\"某事实\"}");
        when(db.getCase(6L)).thenReturn(c);
        when(db.latestDraft(6L)).thenReturn(null);
        when(db.submit(6L, "sales")).thenReturn(true);

        assertTrue(service.submit(6L, "sales"));

        // 未配模板时不分配文号，但仍要落一版降级稿，流程不能断
        verify(db, never()).updateSerial(anyLong(), anyInt(), anyString(), anyInt());
        verify(db).saveDraft(eq(6L), anyString(), eq("system"), eq(DocDbService.ACT_AI_DRAFTED));
    }
}
