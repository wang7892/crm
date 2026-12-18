package cn.cordys.crm.aiagent.service;

import cn.cordys.common.util.JSON;
import cn.cordys.crm.aiagent.dto.knowledge.AiAgentQueryKnowledge.Stored;
import cn.cordys.crm.aiagent.mapper.AiAgentQueryKnowledgeMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.*;
import java.util.*;

/** Files own the Markdown. Organization, permissions, enablement and revision stay in CRM. */
@Service
public class AiAgentSkillDirectory {
    private static final String UNREADABLE = "无法读取 SKILL.md，请检查 UTF-8 编码、文件大小和目录权限";
    private static final String MISSING = "找不到 SKILL.md，请恢复文件或清理这条记录";
    private final AiAgentQueryKnowledgeMapper mapper;
    private final AiAgentSkillFiles files;

    public AiAgentSkillDirectory(AiAgentQueryKnowledgeMapper mapper, AiAgentSkillFiles files) {
        this.mapper = mapper;
        this.files = files;
    }

    /** Chat, the manager and the background task all reconcile under the existing per-organization lock. */
    @Transactional
    public List<Stored> refresh(String org) {
        mapper.ensureLock(org);
        mapper.lock(org);
        return refreshLocked(org);
    }

    List<Stored> refreshLocked(String org) {
        var rows = new ArrayList<>(mapper.listSkills(org));
        if (rows.size() > 100) throw new IllegalArgumentException("组织技能超过容量限制");
        try {
            Path dir = files.directory(org);
            var pending = new LinkedHashSet<>(AiAgentSkillFiles.folders(dir));
            for (Stored row : rows) pending.remove(row.getSkillFolder());
            for (Stored row : rows) {
                if (row.getSkillFolder() == null) {
                    // Upgrading from database-only storage. Never replace an unrelated existing file.
                    String name = row.getName();
                    boolean adopt = pending.contains(name) && sameContent(dir, name, row.getContent());
                    String folder = adopt ? name : freeFolder(dir, row, rows);
                    if (!adopt) files.change(org, folder, null, row.getContent());
                    bind(row, folder);
                    pending.remove(folder);
                }
                updateFromFile(dir, row, rows);
            }
            var errors = new ArrayList<Stored>();
            for (String folder : pending) {
                try {
                    String content = AiAgentSkillFiles.read(dir, folder);
                    if (content == null) continue;
                    String name = AiAgentSkill.parse(content).descriptor().name();
                    var existing = rows.stream().filter(s -> s.getName().equals(name)).toList();
                    if (existing.size() == 1 && MISSING.equals(existing.getFirst().getSkillFileError())) {
                        // An external folder move must not reset a restricted or disabled skill.
                        Stored moved = existing.getFirst();
                        bind(moved, folder);
                        moved.setSkillFileError(null);
                        updateFromFile(dir, moved, rows);
                    } else if (!existing.isEmpty()) {
                        errors.add(error(org, folder, "存在同名技能，请修改文件中的 name"));
                    } else if (rows.size() >= 100) {
                        errors.add(error(org, folder, "已达到 100 个技能的上限，未加载此文件"));
                    } else {
                        rows.add(importFile(org, folder, name, content));
                    }
                } catch (IOException e) {
                    errors.add(error(org, folder, UNREADABLE));
                } catch (IllegalArgumentException e) {
                    errors.add(error(org, folder, e.getMessage()));
                }
            }
            for (var row : rows) {
                if (row.getSkillFileError() == null)
                    row.setSkillManualOnly(AiAgentSkillFiles.manualOnly(dir, row.getSkillFolder()));
            }
            rows.addAll(errors);
            rows.sort(Comparator.comparingLong(Stored::getUpdateTime).reversed());
            return rows;
        } catch (IOException e) {
            throw new UncheckedIOException("无法访问问数技能目录，请检查目录和读写权限", e);
        }
    }

    private void updateFromFile(Path dir, Stored row, List<Stored> rows) {
        String content;
        String name;
        try {
            content = AiAgentSkillFiles.read(dir, row.getSkillFolder());
            if (content == null) {
                row.setSkillFileError(MISSING);
                return;
            }
            name = AiAgentSkill.parse(content).descriptor().name();
            if (content.equals(row.getContent())) return;
        } catch (IOException e) {
            row.setSkillFileError(UNREADABLE);
            return;
        } catch (IllegalArgumentException e) {
            row.setSkillFileError(e.getMessage());
            return;
        }
        if (!name.equals(row.getName()) && rows.stream().anyMatch(other ->
                other != row && name.equals(other.getName()) && overlaps(row, other))) {
            row.setSkillFileError("该数据源已有同名技能，请修改文件中的 name");
            return;
        }
        long previous = row.getRevision();
        row.setName(name);
        row.setContent(content);
        row.setRevision(previous + 1);
        row.setUpdateTime(System.currentTimeMillis());
        if (mapper.update(row, previous) != 1) throw new IllegalStateException("技能已被修改，请刷新后重试");
    }

    private static boolean overlaps(Stored a, Stored b) {
        return a.isAllDatasources() || b.isAllDatasources() || !Collections.disjoint(
                JSON.parseArray(a.getDatasourceIdsJson(), String.class), JSON.parseArray(b.getDatasourceIdsJson(), String.class));
    }

    private Stored importFile(String org, String folder, String name, String content) {
        var row = new Stored();
        row.setId(UUID.randomUUID().toString().replace("-", ""));
        row.setOrganizationId(org);
        row.setKind("SKILL");
        row.setName(name);
        row.setContent(content);
        row.setSynonymsJson("[]");
        row.setAllDatasources(true);
        row.setDatasourceIdsJson("[]");
        row.setEnabled(true);
        row.setRevision(1);
        row.setCreateUser("skill-directory");
        row.setCreateTime(System.currentTimeMillis());
        row.setUpdateTime(row.getCreateTime());
        if (mapper.insert(row) != 1) throw new IllegalStateException("导入技能失败");
        bind(row, folder);
        return row;
    }

    private static Stored error(String org, String folder, String message) {
        var row = new Stored();
        row.setOrganizationId(org);
        row.setKind("SKILL");
        row.setName(folder);
        row.setSkillFolder(folder);
        row.setAllDatasources(true);
        row.setSkillFileError(message);
        return row;
    }

    private static boolean sameContent(Path dir, String folder, String content) {
        try {
            return content.equals(AiAgentSkillFiles.read(dir, folder));
        } catch (IOException e) {
            return false;
        }
    }

    private static String freeFolder(Path dir, Stored row, List<Stored> rows) {
        String name = row.getName();
        if (AiAgentSkillFiles.validFolder(name) && rows.stream().noneMatch(s -> name.equalsIgnoreCase(s.getSkillFolder()))
                && Files.notExists(dir.resolve(name), LinkOption.NOFOLLOW_LINKS)) return name;
        // Distinct data sources may legitimately have two skills with the same name.
        return name + "--" + row.getId();
    }

    private void bind(Stored row, String folder) {
        row.setSkillFolder(folder);
        if (mapper.bindSkillFolder(row) != 1) throw new IllegalStateException("技能目录绑定失败，请刷新后重试");
    }

    void write(Stored row, String oldName, String oldContent, List<Stored> rows) {
        String org = row.getOrganizationId();
        String oldFolder = row.getSkillFolder();
        // A package can contain documentation, templates and other supporting files. Keep its directory binding.
        if (oldFolder != null && (row.getName().equals(oldName) || hasPackageFiles(org, oldFolder))) {
            files.change(org, oldFolder, oldContent, row.getContent());
            try {
                row.setSkillManualOnly(AiAgentSkillFiles.manualOnly(files.directory(org), oldFolder));
            } catch (IOException e) {
                throw new UncheckedIOException("无法读取技能目录", e);
            }
            return;
        }
        try {
            String folder = freeFolder(files.directory(org), row, rows);
            files.change(org, folder, null, row.getContent());
            if (oldFolder != null) files.change(org, oldFolder, oldContent, null);
            bind(row, folder);
        } catch (IOException e) {
            throw new UncheckedIOException("无法创建技能目录", e);
        }
    }

    private boolean hasPackageFiles(String org, String folder) {
        try {
            Path base = files.directory(org).resolve(folder);
            return List.of("references", "assets", "scripts", "agents").stream()
                    .anyMatch(dir -> Files.exists(base.resolve(dir), LinkOption.NOFOLLOW_LINKS));
        } catch (IOException e) {
            throw new UncheckedIOException("无法读取技能目录", e);
        }
    }

    static boolean missing(Stored row) {
        return MISSING.equals(row.getSkillFileError());
    }

    void remove(Stored row) {
        if (missing(row)) return;
        if (row.getSkillFileError() != null) throw new IllegalArgumentException("请先修复或移除异常文件，再刷新技能列表");
        files.change(row.getOrganizationId(), row.getSkillFolder(), row.getContent(), null);
    }
}
