package com.tencent.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tencent.entity.TeamDigestSnapshot;
import com.tencent.config.TeamDigestProperties;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.io.BufferedReader;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 团队播报榜单快照的本地存储：每次播报把「群榜 / 群主榜 / 离职明细」按快照 id 落盘，
 * H5 页通过免登录接口按 id 读取。文件保留最近 N 天，避免无限增长。
 */
@Slf4j
@Service
public class TeamDigestSnapshotService {

    private static final DateTimeFormatter ID_FMT = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss", Locale.ROOT);

    private final ObjectMapper objectMapper;
    private final Path dir;

    public TeamDigestSnapshotService(
            ObjectMapper objectMapper,
            TeamDigestProperties props,
            @Value("${wework.team-digest.snapshot-dir:data/team-digest-snapshots}") String dirStr) {
        this.objectMapper = objectMapper;
        this.dir = Path.of(dirStr);
    }

    /** 生成快照 id：时间 + 随机后缀（同一次播报的团队/企微多份用同一前缀，靠 suffix 区分）。 */
    public String newId(String corpid) {
        String c = corpid == null || corpid.length() < 6 ? "000000" : corpid.substring(0, 6);
        return LocalDateTime.now().format(ID_FMT) + "-" + c + "-" + UUID.randomUUID().toString().substring(0, 4);
    }

    public void save(TeamDigestSnapshot snapshot) {
        if (snapshot == null || snapshot.getId() == null) {
            return;
        }
        try {
            Files.createDirectories(dir);
            Path tmp = dir.resolve(snapshot.getId() + ".tmp");
            Path target = dir.resolve(snapshot.getId() + ".json");
            Files.writeString(tmp, objectMapper.writerWithDefaultPrettyPrinter().writeValueAsString(snapshot),
                    StandardCharsets.UTF_8);
            Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException e) {
            log.warn("[团队播报] 快照写入失败 id={}：{}", snapshot.getId(), e.getMessage());
        }
    }

    /** 读取快照；不存在或损坏返回 null。id 只允许 [A-Za-z0-9-]，防目录穿越。 */
    public TeamDigestSnapshot load(String id) {
        if (id == null || !id.matches("[A-Za-z0-9-]+")) {
            return null;
        }
        Path file = dir.resolve(id + ".json");
        if (!Files.isRegularFile(file)) {
            return null;
        }
        try {
            return objectMapper.readValue(Files.readString(file, StandardCharsets.UTF_8), TeamDigestSnapshot.class);
        } catch (Exception e) {
            log.warn("[团队播报] 快照读取失败 id={}：{}", id, e.getMessage());
            return null;
        }
    }

    private static final Pattern CORPID_PAT = Pattern.compile("\"corpid\"\\s*:\\s*\"([^\"]+)\"");
    private static final Pattern TYPE_PAT = Pattern.compile("\"digestType\"\\s*:\\s*\"([^\"]+)\"");
    private static final int HEAD_CHARS = 1024;

    /** 取某企业最新的「日报」快照（固定链接 s=latest 默认入口；历史快照无类型字段视为日报）。 */
    public TeamDigestSnapshot loadLatest(String corpid) {
        return loadLatestByType(corpid, "DAILY");
    }

    /**
     * 按企业类型取最新快照（固定链接 tab 切换用）：按文件名倒序，先只读头部 1KB 校验
     * digestType / corpid，命中后才完整反序列化，避免某类型尚未生成时全目录读大文件。
     * 历史快照无 digestType 字段，按 DAILY 兼容；其 corpid 在 roomOwners 之后，用文件名前缀粗筛后再精确校验。
     */
    public TeamDigestSnapshot loadLatestByType(String corpid, String digestType) {
        if (corpid == null || corpid.isBlank() || !Files.isDirectory(dir)) {
            return null;
        }
        String want = corpid.trim();
        String wantType = normalizeType(digestType);
        String namePrefix = want.length() >= 6 ? "-" + want.substring(0, 6) + "-" : null;
        try (var stream = Files.list(dir)) {
            List<Path> files = stream.filter(Files::isRegularFile)
                    .filter(p -> p.getFileName().toString().endsWith(".json"))
                    .sorted((a, b) -> b.getFileName().toString().compareTo(a.getFileName().toString()))
                    .toList();
            for (Path p : files) {
                String name = p.getFileName().toString();
                try {
                    String head = readHead(p, HEAD_CHARS);
                    Matcher tm = TYPE_PAT.matcher(head);
                    if (!wantType.equals(normalizeType(tm.find() ? tm.group(1) : null))) {
                        continue;
                    }
                    Matcher cm = CORPID_PAT.matcher(head);
                    if (cm.find()) {
                        if (!want.equalsIgnoreCase(cm.group(1))) continue;
                    } else if (namePrefix == null || !name.contains(namePrefix)) {
                        continue;
                    }
                    TeamDigestSnapshot s = objectMapper.readValue(
                            Files.readString(p, StandardCharsets.UTF_8), TeamDigestSnapshot.class);
                    if (s == null || s.getCorpid() == null || !want.equalsIgnoreCase(s.getCorpid().trim())) {
                        continue;
                    }
                    if (!wantType.equals(normalizeType(s.getDigestType()))) {
                        continue;
                    }
                    return s;
                } catch (Exception ignore) {
                    // 单文件损坏跳过
                }
            }
        } catch (IOException e) {
            log.warn("[团队播报] 扫描快照目录失败：{}", e.getMessage());
        }
        return null;
    }

    private static String normalizeType(String t) {
        return t == null || t.isBlank() ? "DAILY" : t.trim().toUpperCase(Locale.ROOT);
    }

    private static String readHead(Path p, int maxChars) throws IOException {
        try (BufferedReader r = Files.newBufferedReader(p, StandardCharsets.UTF_8)) {
            char[] buf = new char[maxChars];
            int n = r.read(buf);
            return n <= 0 ? "" : new String(buf, 0, n);
        }
    }

    /** 清理超过保留天数的快照（按文件名前缀日期 yyyyMMdd）。 */
    public void prune(int retentionDays) {
        if (retentionDays <= 0 || !Files.isDirectory(dir)) {
            return;
        }
        String cutoff = LocalDateTime.now().minusDays(retentionDays).format(DateTimeFormatter.ofPattern("yyyyMMdd"));
        try (var stream = Files.list(dir)) {
            List<Path> old = stream.filter(Files::isRegularFile)
                    .filter(p -> p.getFileName().toString().endsWith(".json"))
                    .filter(p -> {
                        String name = p.getFileName().toString();
                        return name.length() >= 8 && name.substring(0, 8).compareTo(cutoff) < 0;
                    })
                    .toList();
            for (Path p : old) {
                try {
                    Files.deleteIfExists(p);
                } catch (IOException ignore) {
                    // 单文件删除失败不影响其它
                }
            }
            if (!old.isEmpty()) {
                log.info("[团队播报] 已清理过期快照 {} 个", old.size());
            }
        } catch (IOException e) {
            log.warn("[团队播报] 扫描快照目录失败：{}", e.getMessage());
        }
    }
}
