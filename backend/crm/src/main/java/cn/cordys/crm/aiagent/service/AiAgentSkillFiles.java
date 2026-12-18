package cn.cordys.crm.aiagent.service;

import cn.cordys.context.OrganizationContext;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.*;

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;

/** Only direct child directories and their regular SKILL.md are managed. */
@Slf4j
@Component
public class AiAgentSkillFiles {
    private static final String FILE = "SKILL.md";
    private static final int MAX_BYTES = 48000;
    private final Path root;

    public AiAgentSkillFiles(@Value("${crm.ai-agent.skills.root:${CRM_AI_AGENT_SKILLS_ROOT:}}") String configured,
                             @Value("${crm.project-root:}") String projectRoot) {
        root = (configured.isBlank() ? project(projectRoot).resolve("skills") : Path.of(configured))
                .toAbsolutePath().normalize();
    }

    private static Path project(String configured) {
        if (!configured.isBlank()) return Path.of(configured);
        Path work = Path.of("").toAbsolutePath();
        // Also handle an IDE or Maven launch from backend/app or backend/crm.
        for (Path dir = work; dir != null; dir = dir.getParent()) {
            if (Files.isRegularFile(dir.resolve("pom.xml")) && Files.isDirectory(dir.resolve("backend/crm")))
                return dir;
        }
        return work;
    }

    private static Path namespace(String org) {
        if (org == null || org.isBlank()) throw new IllegalArgumentException("技能组织不能为空");
        if (OrganizationContext.DEFAULT_ORGANIZATION_ID.equals(org)) return Path.of("");
        String segment = org.matches("[0-9]{1,64}") ? org
                : "id-" + HexFormat.of().formatHex(org.getBytes(StandardCharsets.UTF_8));
        return Path.of(".organizations", segment);
    }

    static String relative(String org, String folder) {
        return namespace(org).resolve(folder).resolve(FILE).toString().replace('\\', '/');
    }

    static boolean validFolder(String folder) {
        return folder != null && folder.length() <= 128 && folder.matches("[\\p{L}0-9_][\\p{L}0-9_-]*")
                && !folder.matches("(?i)con|prn|aux|nul|com[1-9]|lpt[1-9]");
    }

    Path directory(String org) throws IOException {
        Path dir = root.resolve(namespace(org));
        Files.createDirectories(root);
        checkDirectory(root);
        Path current = root;
        for (Path segment : namespace(org)) {
            if (segment.toString().isEmpty()) continue;
            current = current.resolve(segment);
            if (Files.notExists(current, NOFOLLOW_LINKS)) Files.createDirectory(current);
            checkDirectory(current);
        }
        return dir;
    }

    private static void checkDirectory(Path path) throws IOException {
        var attrs = Files.readAttributes(path, BasicFileAttributes.class, NOFOLLOW_LINKS);
        if (!attrs.isDirectory() || attrs.isSymbolicLink() || attrs.isOther())
            throw new IOException("技能路径必须是普通目录");
    }

    static List<String> folders(Path dir) throws IOException {
        List<String> names = new ArrayList<>();
        try (var stream = Files.newDirectoryStream(dir)) {
            for (Path child : stream) {
                String folder = child.getFileName().toString();
                if (!validFolder(folder) || !Files.isDirectory(child, NOFOLLOW_LINKS)) continue;
                try {
                    checkDirectory(child);
                    if (!Files.notExists(child.resolve(FILE), NOFOLLOW_LINKS)) names.add(folder);
                } catch (IOException e) {
                    log.warn("Ignoring inaccessible skill folder {}", folder);
                }
            }
        }
        names.sort(String::compareTo);
        return names;
    }

    private static Path file(Path dir, String folder, boolean create) throws IOException {
        if (!validFolder(folder)) throw new IOException("无效技能目录名");
        checkDirectory(dir);
        Path child = dir.resolve(folder);
        if (create && Files.notExists(child, NOFOLLOW_LINKS)) Files.createDirectory(child);
        checkDirectory(child);
        return child.resolve(FILE);
    }

    static String read(Path dir, String folder) throws IOException {
        if (!validFolder(folder)) throw new IOException("无效技能目录名");
        if (Files.notExists(dir.resolve(folder), NOFOLLOW_LINKS)) return null;
        Path path = file(dir, folder, false);
        if (Files.notExists(path, NOFOLLOW_LINKS)) return null;
        return readText(path);
    }

    /** A Codex package can further restrict implicit invocation. It can never grant new tools or access. */
    static boolean manualOnly(Path dir, String folder) {
        try {
            Path agents = file(dir, folder, false).getParent().resolve("agents");
            if (Files.notExists(agents, NOFOLLOW_LINKS)) return false;
            checkDirectory(agents);
            Path config = agents.resolve("openai.yaml");
            if (Files.notExists(config, NOFOLLOW_LINKS)) return false;
            Object content = AiAgentSkill.yaml(readText(config));
            if (!(content instanceof Map<?, ?> root)) return true;
            if (!root.containsKey("policy")) return false;
            if (!(root.get("policy") instanceof Map<?, ?> policy)) return true;
            return policy.containsKey("allow_implicit_invocation")
                    && !"true".equalsIgnoreCase(String.valueOf(policy.get("allow_implicit_invocation")));
        } catch (IOException | RuntimeException e) {
            return true;
        }
    }

    private static String readText(Path path) throws IOException {
        var attrs = Files.readAttributes(path, BasicFileAttributes.class, NOFOLLOW_LINKS);
        if (!attrs.isRegularFile() || attrs.isSymbolicLink() || attrs.isOther() || attrs.size() > MAX_BYTES)
            throw new IOException("无效技能文件或文件过大");
        try (var input = Files.newInputStream(path, NOFOLLOW_LINKS)) {
            byte[] bytes = input.readNBytes(MAX_BYTES + 1);
            if (bytes.length > MAX_BYTES) throw new IOException("技能文件过大");
            return StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString();
        }
    }

    private static final int REFERENCE_BYTES = 48000;

    /** List names only, after selection. Do not follow links, junctions or arbitrary paths from a prompt. */
    List<String> resources(String org, String folder) {
        if (folder == null) return List.of();
        try {
            Path base = file(directory(org), folder, false).getParent();
            var names = new ArrayList<String>();
            for (String type : List.of("references", "assets")) {
                Path dir = base.resolve(type);
                if (Files.notExists(dir, NOFOLLOW_LINKS)) continue;
                checkDirectory(dir);
                collect(base, dir, names, 0, new int[]{0});
            }
            names.sort(String::compareTo);
            return List.copyOf(names);
        } catch (IOException | DirectoryIteratorException e) {
            throw new IllegalArgumentException("无法读取技能资源目录，请检查路径和权限");
        }
    }

    private static void collect(Path base, Path dir, List<String> names, int depth, int[] visited) throws IOException {
        try (var entries = Files.newDirectoryStream(dir)) {
            for (var path : entries) {
                if (++visited[0] > 256) throw new IllegalArgumentException("技能资源目录条目过多，请精简文件");
                String key = base.relativize(path).toString().replace('\\', '/');
                if (!validPart(path.getFileName().toString()) || key.length() > 160) continue;
                var attrs = Files.readAttributes(path, BasicFileAttributes.class, NOFOLLOW_LINKS);
                if (attrs.isOther() || attrs.isSymbolicLink()) continue;
                if (attrs.isDirectory() && depth < 3) collect(base, path, names, depth + 1, visited);
                if (attrs.isRegularFile() && allowedResource(key)) {
                    if (names.size() >= 64) throw new IllegalArgumentException("每个技能最多支持 64 个资源文件");
                    names.add(key);
                }
            }
        }
    }

    private static boolean validPart(String part) {
        return part.matches("[\\p{L}0-9_-][\\p{L}0-9_ .()（）-]{0,99}") && !part.endsWith(".") && !part.endsWith(" ")
                && !part.matches("(?i)(con|prn|aux|nul|com[1-9]|lpt[1-9])(?:\\..*)?");
    }

    private static boolean allowedResource(String key) {
        return key.startsWith("references/") && key.matches("(?i).+\\.(?:md|txt|csv|json|yaml|yml)")
                || key.startsWith("assets/") && key.toLowerCase(Locale.ROOT).endsWith(".xlsx");
    }

    byte[] resource(String org, String folder, String key) {
        if (key == null || key.length() > 160 || !allowedResource(key)) throw new IllegalArgumentException("技能资源路径无效");
        String[] parts = key.split("/", -1);
        if (parts.length > 5 || !Arrays.stream(parts).allMatch(AiAgentSkillFiles::validPart))
            throw new IllegalArgumentException("技能资源路径无效");
        int limit = key.startsWith("references/") ? REFERENCE_BYTES : AiAgentSkillReport.MAX_TEMPLATE_BYTES;
        try {
            Path path = file(directory(org), folder, false).getParent();
            for (String part : parts) {
                checkDirectory(path);
                path = path.resolve(part);
            }
            var attrs = Files.readAttributes(path, BasicFileAttributes.class, NOFOLLOW_LINKS);
            if (!attrs.isRegularFile() || attrs.isSymbolicLink() || attrs.isOther() || attrs.size() > limit)
                throw new IOException();
            try (var in = Files.newInputStream(path, NOFOLLOW_LINKS)) {
                byte[] bytes = in.readNBytes(limit + 1);
                if (bytes.length > limit) throw new IOException();
                return bytes;
            }
        } catch (IOException e) {
            throw new IllegalArgumentException("技能资源不可用或超过大小限制，请检查 " + key);
        }
    }

    String reference(String org, String folder, String key) {
        if (!key.startsWith("references/")) throw new IllegalArgumentException("无效参考文件");
        try {
            String text = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(resource(org, folder, key))).toString();
            if (text.indexOf('\0') >= 0 || text.length() > 12000) throw new IllegalArgumentException("技能参考文件应为最多 12000 字符的文本");
            return text;
        } catch (java.nio.charset.CharacterCodingException e) {
            throw new IllegalArgumentException("技能参考文件须为 UTF-8 编码");
        }
    }

    /** Compare with the last observed bytes, then write via a temporary sibling. Never remove other assets. */
    void change(String org, String folder, String expected, String next) {
        try {
            Path dir = directory(org);
            replace(dir, folder, expected, next);
            if (!TransactionSynchronizationManager.isSynchronizationActive()) return;
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override public void afterCompletion(int status) {
                    try {
                        if (status == STATUS_ROLLED_BACK) {
                            // Never overwrite an independent edit made after this transaction's write.
                            replace(directory(org), folder, next, expected);
                        }
                        if ((status == STATUS_COMMITTED && next == null) || (status == STATUS_ROLLED_BACK && expected == null)) {
                            Path parent = file(directory(org), folder, false).getParent();
                            Files.deleteIfExists(parent);
                        }
                    } catch (DirectoryNotEmptyException ignored) {
                        // Preserve any files the user added alongside SKILL.md.
                    } catch (IOException | RuntimeException e) {
                        log.warn("Could not finalize skill file change, org={}, folder={}, error={}",
                                org, folder, e.getClass().getSimpleName());
                    }
                }
            });
        } catch (IOException e) {
            throw new UncheckedIOException("无法同步 SKILL.md，请检查技能目录、文件格式和读写权限", e);
        }
    }

    private static void replace(Path dir, String folder, String expected, String next) throws IOException {
        Path target = file(dir, folder, next != null);
        if (next == null) {
            verify(dir, folder, expected);
            Files.delete(target);
            return;
        }
        Path temp = Files.createTempFile(target.getParent(), ".cordys-", ".tmp");
        try {
            Files.writeString(temp, next, StandardCharsets.UTF_8, StandardOpenOption.TRUNCATE_EXISTING, NOFOLLOW_LINKS);
            verify(dir, folder, expected);
            if (expected == null) Files.move(temp, target);
            else {
                try {
                    Files.move(temp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                } catch (AtomicMoveNotSupportedException e) {
                    Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING);
                }
            }
        } finally {
            Files.deleteIfExists(temp);
        }
    }

    private static void verify(Path dir, String folder, String expected) throws IOException {
        if (!Objects.equals(read(dir, folder), expected))
            throw new IllegalArgumentException("本地 SKILL.md 已变更，请刷新后重试");
    }
}
