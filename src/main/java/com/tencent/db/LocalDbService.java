package com.tencent.db;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tencent.entity.BranchCompany;
import com.tencent.entity.WeWorkConfig;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;

/**
 * 本地「库」：进程内统一读写 {@code data/} 下配置文件、流水与断点文件（非关系型 DB，仅为文件访问集中层）。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class LocalDbService {

    private final ObjectMapper objectMapper;

    private final Object jsonlAppendMonitor = new Object();

    public record ReplyTimeoutSlaLoadResult(ReplyTimeoutSlaState state, boolean readFailed) {}

    /** 企业微信多租户 JSON 配置列表 */
    public List<WeWorkConfig> readWeWorkConfigs(Path path) throws IOException {
        if (!Files.exists(path)) {
            return new ArrayList<>();
        }
        byte[] bytes = Files.readAllBytes(path);
        if (bytes.length == 0) {
            return new ArrayList<>();
        }
        List<WeWorkConfig> list = objectMapper.readValue(bytes, new TypeReference<>() {});
        return list != null ? new ArrayList<>(list) : new ArrayList<>();
    }

    public void writeWeWorkConfigs(Path path, List<WeWorkConfig> configs) throws IOException {
        Files.createDirectories(path.getParent());
        objectMapper.writerWithDefaultPrettyPrinter().writeValue(path.toFile(), configs);
    }

    /** 分公司主体 JSON 列表 */
    public List<BranchCompany> readBranchCompanies(Path path) throws IOException {
        if (!Files.exists(path)) {
            return new ArrayList<>();
        }
        byte[] bytes = Files.readAllBytes(path);
        if (bytes.length == 0) {
            return new ArrayList<>();
        }
        List<BranchCompany> list = objectMapper.readValue(bytes, new TypeReference<>() {});
        return list != null ? new ArrayList<>(list) : new ArrayList<>();
    }

    public void writeBranchCompanies(Path path, List<BranchCompany> branches) throws IOException {
        Files.createDirectories(path.getParent());
        objectMapper.writerWithDefaultPrettyPrinter().writeValue(path.toFile(), branches);
    }

    /** 敏感词库：按行 UTF-8 文本 */
    public void ensureSensitiveWordFile(Path path) throws IOException {
        Files.createDirectories(path.getParent());
        if (!Files.exists(path)) {
            Files.writeString(path, "", StandardCharsets.UTF_8);
        }
    }

    public List<String> readAllLinesUtf8(Path path) throws IOException {
        return Files.readAllLines(path, StandardCharsets.UTF_8);
    }

    public void writeLinesUtf8(Path path, List<String> lines) throws IOException {
        Files.createDirectories(path.getParent());
        Files.write(path, lines, StandardCharsets.UTF_8);
    }

    /** 会话存档 JNI 拉取断点（单行 long 文本） */
    public long readFinanceSeq(Path path) throws IOException {
        if (!Files.exists(path)) {
            return 0L;
        }
        String text = Files.readString(path, StandardCharsets.UTF_8).trim();
        if (text.isEmpty()) {
            return 0L;
        }
        try {
            return Long.parseLong(text);
        } catch (NumberFormatException e) {
            throw new IOException("seq 存储文件内容非法（应为单行 long）: " + path, e);
        }
    }

    public void writeFinanceSeq(Path path, long seq) throws IOException {
        Path parent = path.getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        Files.writeString(path, Long.toString(seq), StandardCharsets.UTF_8);
    }

    public ReplyTimeoutSlaLoadResult loadReplyTimeoutSlaState(Path path) {
        if (!Files.exists(path)) {
            return new ReplyTimeoutSlaLoadResult(new ReplyTimeoutSlaState(), false);
        }
        try {
            byte[] bytes = Files.readAllBytes(path);
            if (bytes.length == 0) {
                return new ReplyTimeoutSlaLoadResult(new ReplyTimeoutSlaState(), false);
            }
            ReplyTimeoutSlaState s = objectMapper.readValue(bytes, ReplyTimeoutSlaState.class);
            if (s.rooms == null) {
                s.rooms = new LinkedHashMap<>();
            }
            return new ReplyTimeoutSlaLoadResult(s, false);
        } catch (IOException e) {
            log.warn("[LocalDb] 读取回复 SLA 状态失败，将使用空状态且建议本轮不写回 path={}", path.toAbsolutePath(), e);
            return new ReplyTimeoutSlaLoadResult(new ReplyTimeoutSlaState(), true);
        }
    }

    public void saveReplyTimeoutSlaState(Path stateBaseDir, Path path, ReplyTimeoutSlaState state) throws IOException {
        Files.createDirectories(stateBaseDir);
        objectMapper.writerWithDefaultPrettyPrinter().writeValue(path.toFile(), state);
    }

    /**
     * 整文件重写 JSONL（UTF-8），与 {@link #appendJsonl} 共用锁，避免与追加交错导致损坏。
     *
     * @param contentLines 不含换行符的各行；写盘后末尾带系统换行（若有内容）。
     */
    public void rewriteJsonl(Path baseDir, String fileName, List<String> contentLines) throws IOException {
        if (fileName == null || fileName.isBlank()) {
            throw new IllegalArgumentException("fileName must not be blank");
        }
        if (fileName.indexOf('/') >= 0 || fileName.indexOf('\\') >= 0 || fileName.contains("..")) {
            throw new IllegalArgumentException("fileName must be a plain file name segment");
        }
        Path normalizedBase = baseDir.normalize().toAbsolutePath();
        Path path = normalizedBase.resolve(fileName).normalize();
        if (!path.startsWith(normalizedBase)) {
            throw new IllegalArgumentException("fileName escapes baseDir");
        }
        synchronized (jsonlAppendMonitor) {
            Files.createDirectories(baseDir);
            if (contentLines == null || contentLines.isEmpty()) {
                Files.writeString(path, "", StandardCharsets.UTF_8);
                return;
            }
            String body = String.join(System.lineSeparator(), contentLines);
            Files.writeString(path, body + System.lineSeparator(), StandardCharsets.UTF_8);
        }
    }

    /**
     * 在 {@code baseDir} 下向指定文件名追加一行 JSONL（UTF-8）。
     *
     * @param fileName 仅允许单层文件名（不得含路径分隔或 {@code ..}），例如 {@code wwxxx_notify.jsonl}
     */
    public void appendJsonl(Path baseDir, String fileName, String jsonLine) throws IOException {
        if (fileName == null || fileName.isBlank()) {
            throw new IllegalArgumentException("fileName must not be blank");
        }
        if (fileName.indexOf('/') >= 0 || fileName.indexOf('\\') >= 0 || fileName.contains("..")) {
            throw new IllegalArgumentException("fileName must be a plain file name segment");
        }
        Path normalizedBase = baseDir.normalize().toAbsolutePath();
        Path path = normalizedBase.resolve(fileName).normalize();
        if (!path.startsWith(normalizedBase)) {
            throw new IllegalArgumentException("fileName escapes baseDir");
        }
        synchronized (jsonlAppendMonitor) {
            Files.createDirectories(baseDir);
            Files.writeString(
                    path,
                    jsonLine + System.lineSeparator(),
                    StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE,
                    StandardOpenOption.APPEND);
        }
    }
}
