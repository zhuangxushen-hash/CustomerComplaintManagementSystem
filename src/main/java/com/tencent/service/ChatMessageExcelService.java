package com.tencent.service;

import com.tencent.db.ChatMessage;
import com.tencent.db.ChatMessageArchiveDbService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.poi.ss.usermodel.Cell;
import org.apache.poi.ss.usermodel.CellStyle;
import org.apache.poi.ss.usermodel.Font;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.ss.usermodel.Workbook;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.io.OutputStream;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Set;

/**
 * 会话内容导出为 Excel（.xlsx）。
 * <p>仅在 {@code archiveJdbcTemplate} 装配（即会话存档入库启用）时存在。</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
@ConditionalOnBean(name = "archiveJdbcTemplate")
public class ChatMessageExcelService {

    private final ChatMessageArchiveDbService archiveDbService;
    private final ContactDirectoryService contactDirectoryService;

    private static final DateTimeFormatter TIME_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    private static final String[] HEADERS = {
            "序号", "发送时间", "企业ID", "租户", "群名", "消息类型", "发送方角色", "发送方",
            "发送人姓名", "所属团队", "团队判定依据", "消息内容"
    };

    /** 导出查询结果到 xlsx（corpIds 为分公司范围隔离后的可见企业集合，兼容旧调用）。 */
    public void exportToExcel(String corpidKey, String roomid, String keyword,
                              java.time.LocalDateTime start, java.time.LocalDateTime end,
                              int maxRows, List<String> corpIds, OutputStream out) throws IOException {
        exportToExcel(corpidKey, roomid, keyword, start, end, maxRows, corpIds, null, out);
    }

    /** 导出查询结果到 xlsx（roomIds 为群名匹配到的 roomid 集合，{@code null}=不按群过滤）。 */
    public void exportToExcel(String corpidKey, String roomid, String keyword,
                              java.time.LocalDateTime start, java.time.LocalDateTime end,
                              int maxRows, List<String> corpIds, Set<String> roomIds, OutputStream out) throws IOException {
        List<ChatMessage> rows = archiveDbService.export(corpidKey, roomid, keyword, start, end, maxRows, corpIds, roomIds);
        // 与列表保持一致：补上发送人姓名与所属团队（群主部门完整路径）
        contactDirectoryService.enrich(rows);
        try (Workbook wb = new XSSFWorkbook()) {
            Sheet sheet = wb.createSheet("会话存档");
            CellStyle headerStyle = wb.createCellStyle();
            Font headerFont = wb.createFont();
            headerFont.setBold(true);
            headerStyle.setFont(headerFont);

            Row header = sheet.createRow(0);
            for (int i = 0; i < HEADERS.length; i++) {
                Cell c = header.createCell(i);
                c.setCellValue(HEADERS[i]);
                c.setCellStyle(headerStyle);
            }

            int rowIdx = 1;
            for (ChatMessage m : rows) {
                Row r = sheet.createRow(rowIdx++);
                r.createCell(0).setCellValue(rowIdx - 1);
                r.createCell(1).setCellValue(m.getMsgTime() != null ? TIME_FMT.format(m.getMsgTime()) : "");
                r.createCell(2).setCellValue(m.getCorpid());
                r.createCell(3).setCellValue(m.getTenantName());
                r.createCell(4).setCellValue(m.getGroupName() != null && !m.getGroupName().isBlank()
                        ? m.getGroupName() : m.getRoomid());
                r.createCell(5).setCellValue(m.getMsgtype());
                r.createCell(6).setCellValue(m.getSenderRole());
                r.createCell(7).setCellValue(m.getSenderId());
                r.createCell(8).setCellValue(m.getSenderName() != null ? m.getSenderName() : "");
                r.createCell(9).setCellValue(m.getOwnerDeptPath() != null ? m.getOwnerDeptPath() : "");
                r.createCell(10).setCellValue(m.getTeamBasis() != null ? m.getTeamBasis() : "");
                r.createCell(11).setCellValue(m.getContent() != null ? m.getContent() : "");
            }

            // 自动列宽
            for (int i = 0; i < HEADERS.length; i++) {
                sheet.setColumnWidth(i, 20 * 256);
            }
            wb.write(out);
        }
    }
}