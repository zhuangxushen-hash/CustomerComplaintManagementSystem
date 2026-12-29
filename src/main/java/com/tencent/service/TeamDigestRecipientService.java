package com.tencent.service;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tencent.entity.TeamDigestRecipient;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.stream.Collectors;

/**
 * 团队播报名单存储：按企业（corpid）分文件，{@code data/team-digest-recipients/{corpid}.json}。
 * <p>每份文件是一个数组，每条一个 {@link TeamDigestRecipient}；原子写（临时文件 + move），
 * 避免播报读取时读到半截文件。这样分公司用户只能读写自己企业的名单，实现真正的权限隔离。</p>
 *
 * <p>兼容：若旧的单文件 {@code data/team-digest-recipients.json} 存在，读取时会并入返回，
 * 但保存只写新结构（corpid 分文件）。</p>
 */
@Slf4j
@Service
public class TeamDigestRecipientService {

    private final ObjectMapper objectMapper;
    private final Path storeDir;
    private final Path legacyFile;
    private final Object lock = new Object();

    public TeamDigestRecipientService(
            ObjectMapper objectMapper,
            @Value("${wework.team-digest.recipients-store-dir:data/team-digest-recipients}") String storeDirStr,
            @Value("${wework.team-digest.recipients-store-path:data/team-digest-recipients.json}") String legacyPathStr) {
        this.objectMapper = objectMapper;
        this.storeDir = Path.of(storeDirStr);
        this.legacyFile = Path.of(legacyPathStr);
    }

    private Path fileFor(String corpid) {
        // corpid 都是 ASCII（ww 开头字母数字），但仍做基本清洗防路径穿越
        String safe = (corpid == null ? "unknown" : corpid.trim()).replaceAll("[^A-Za-z0-9_-]", "_");
        return storeDir.resolve(safe + ".json");
    }

    /** 读某企业的全部名单；文件不存在或损坏返回空列表（不抛异常影响后台页面）。 */
    public List<TeamDigestRecipient> listByCorp(String corpid) {
        synchronized (lock) {
            return readLocked(fileFor(corpid));
        }
    }

    /** 读所有企业的名单（跨企业合并，供播报运行时使用）。 */
    public List<TeamDigestRecipient> listAll() {
        synchronized (lock) {
            List<TeamDigestRecipient> all = new ArrayList<>();
            if (Files.isDirectory(storeDir)) {
                try (java.util.stream.Stream<Path> files = Files.list(storeDir)) {
                    List<Path> sorted = files.filter(p -> p.toString().endsWith(".json"))
                            .sorted().collect(Collectors.toList());
                    for (Path p : sorted) {
                        all.addAll(readLocked(p));
                    }
                } catch (IOException e) {
                    log.warn("[团队播报] 列目录失败 path={}：{}", storeDir.toAbsolutePath(), e.getMessage());
                }
            }
            // 兼容旧单文件
            if (Files.exists(legacyFile) && !legacyFile.equals(fileFor(""))) {
                all.addAll(readLocked(legacyFile));
            }
            return all;
        }
    }

    /** 仅启用的管理层（MANAGER），按企业。 */
    public List<TeamDigestRecipient> listManagersByCorp(String corpid) {
        return listByCorp(corpid).stream()
                .filter(TeamDigestRecipient::isEnabled)
                .filter(TeamDigestRecipient::isManager)
                .collect(Collectors.toList());
    }

    /** 仅启用的管理层（MANAGER），全量（播报运行时兜底用）。 */
    public List<TeamDigestRecipient> listManagers() {
        return listAll().stream()
                .filter(TeamDigestRecipient::isEnabled)
                .filter(TeamDigestRecipient::isManager)
                .collect(Collectors.toList());
    }

    /** 覆盖写入某企业的名单（后台整页保存用）。 */
    public void saveAll(String corpid, List<TeamDigestRecipient> recipients) {
        List<TeamDigestRecipient> safe = recipients == null ? new ArrayList<>() : new ArrayList<>(recipients);
        List<TeamDigestRecipient> deduped = safe.stream()
                .filter(Objects::nonNull)
                .filter(r -> r.getUserid() != null && !r.getUserid().isBlank())
                .map(r -> { r.setUserid(r.getUserid().trim()); r.setCorpid(corpid); return r; })
                .collect(Collectors.toMap(
                        r -> nvl(r.getRole()) + "|" + r.getUserid(),
                        r -> r,
                        (a, b) -> a,
                        java.util.LinkedHashMap::new))
                .values().stream().collect(Collectors.toList());
        synchronized (lock) {
            writeLocked(fileFor(corpid), deduped);
        }
    }

    /** 已有企业的 corpid 列表（从名单文件名推断），供后台显示哪些企业已配名单。 */
    public List<String> listConfiguredCorpids() {
        List<String> out = new ArrayList<>();
        if (Files.isDirectory(storeDir)) {
            try (java.util.stream.Stream<Path> files = Files.list(storeDir)) {
                files.filter(p -> p.toString().endsWith(".json"))
                        .forEach(p -> {
                            String n = p.getFileName().toString();
                            out.add(n.substring(0, n.length() - 5));
                        });
            } catch (IOException e) {
                log.warn("[团队播报] 列名单目录失败：{}", e.getMessage());
            }
        }
        java.util.Collections.sort(out);
        return out;
    }

    private List<TeamDigestRecipient> readLocked(Path path) {
        if (!Files.exists(path)) {
            return new ArrayList<>();
        }
        try {
            String json = Files.readString(path, StandardCharsets.UTF_8);
            if (json == null || json.isBlank()) {
                return new ArrayList<>();
            }
            List<TeamDigestRecipient> list = objectMapper.readValue(json, new TypeReference<List<TeamDigestRecipient>>() {});
            return list == null ? new ArrayList<>() : list;
        } catch (Exception e) {
            log.warn("[团队播报] 读取名单失败 path={}，按空名单处理：{}", path.toAbsolutePath(), e.getMessage());
            return new ArrayList<>();
        }
    }

    private void writeLocked(Path path, List<TeamDigestRecipient> list) {
        try {
            Files.createDirectories(path.getParent());
            Path tmp = path.resolveSibling(path.getFileName() + ".tmp");
            String json = objectMapper.writerWithDefaultPrettyPrinter().writeValueAsString(list);
            Files.writeString(tmp, json, StandardCharsets.UTF_8);
            Files.move(tmp, path, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException e) {
            log.warn("[团队播报] 写入名单失败 path={}：{}", path.toAbsolutePath(), e.getMessage());
            throw new IllegalStateException("名单保存失败：" + e.getMessage(), e);
        }
    }

    private static String nvl(String s) {
        return s == null ? "" : s;
    }
}
