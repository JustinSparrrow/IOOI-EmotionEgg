package com.iooi.agent.council;

import com.iooi.agent.council.AgentPersonaProfile.VoiceProfile;
import com.iooi.agent.llm.HardwareAssetWhitelist;
import com.iooi.common.web.ApiException;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Component;
import org.yaml.snakeyaml.DumperOptions;
import org.yaml.snakeyaml.Yaml;

/**
 * 零硬编码、支持运行时热更新持久化的多智能体花名册管理器。
 *
 * <p>存储策略：
 * <ul>
 *   <li>首次启动时自动将 {@code classpath:agents/} 默认模板复制到可写目录（默认 {@code ./data/agents/}）；</li>
 *   <li>通过可视化管理界面增删 Agent、修改 Prompt、上传 5 秒音色克隆样本时，原子写回 {@code data/agents/}
 *       并实时刷新内存快照，无需重启 Spring Boot，也不污染 Git 源码；</li>
 *   <li>同时提供 {@link #resetToDefaults()}，改乱后可一键恢复默认《头脑特工队》配置。</li>
 * </ul>
 */
@Component
public class AgentRosterLoader {

    private static final String DEFAULT_ROSTER_CLASSPATH = "agents/roster.yml";
    private static final Pattern SAFE_ID_PATTERN = Pattern.compile("^[a-z][a-z0-9_-]{1,31}$");
    private static final Set<String> ALLOWED_AUDIO_EXTS = Set.of("wav", "mp3", "webm", "ogg", "m4a", "flac");
    private static final long MAX_VOICE_SAMPLE_BYTES = 10L * 1024L * 1024L;

    private final Path dataDir;
    private final String defaultClasspathRoster;

    // 不可变快照对象，配合 synchronized 写操作保证并发读写线程安全
    private volatile RosterSnapshot snapshot;

    @Autowired
    public AgentRosterLoader(@Value("${app.agents.data-dir:data/agents}") String dataDirPath) {
        this(Path.of(dataDirPath), DEFAULT_ROSTER_CLASSPATH);
    }

    /**
     * 供单元测试使用的纯只读构造器（直接从 classpath 加载，不读写磁盘目录）。
     */
    public AgentRosterLoader() {
        this.dataDir = null;
        this.defaultClasspathRoster = DEFAULT_ROSTER_CLASSPATH;
        this.snapshot = loadFromClasspath(DEFAULT_ROSTER_CLASSPATH);
    }

    AgentRosterLoader(Path dataDir, String defaultClasspathRoster) {
        this.dataDir = dataDir;
        this.defaultClasspathRoster = defaultClasspathRoster;
        seedDataDirIfNeeded();
        this.snapshot = loadFromDataDir();
    }

    public int getMaxSpeakersPerTurn() {
        return snapshot.maxSpeakersPerTurn();
    }

    public String getRawBaseRules() {
        return snapshot.baseRulesTemplate();
    }

    /**
     * 获取渲染好硬件白名单枚举的全体角色共享底线规则。
     */
    public String getRenderedBaseRules() {
        return snapshot.baseRulesTemplate().replace(
                "{{allowed_assets}}",
                String.join(", ", HardwareAssetWhitelist.ORDERED_ASSETS)
        ).trim();
    }

    public List<AgentPersonaProfile> getAllRoles() {
        return snapshot.orderedRoles();
    }

    public Optional<AgentPersonaProfile> findById(String roleId) {
        if (roleId == null) {
            return Optional.empty();
        }
        return Optional.ofNullable(snapshot.roleById().get(roleId.trim().toLowerCase(Locale.ROOT)));
    }

    /**
     * 新增或更新一个 Agent 角色并立即热生效落盘。
     */
    public synchronized AgentPersonaProfile upsertRole(AgentPersonaProfile candidate, boolean createOnly) {
        AgentPersonaProfile validated = validateProfile(candidate);
        RosterSnapshot current = this.snapshot;
        boolean exists = current.roleById().containsKey(validated.id());
        if (createOnly && exists) {
            throw ApiException.conflict("角色 ID 已存在: " + validated.id());
        }
        if (!createOnly && !exists) {
            throw ApiException.notFound("角色不存在: " + validated.id());
        }

        // 若编辑请求未传 reference_audio（为 null），保留该角色此前绑定的声纹；若显式传入空串 "" 则允许解绑恢复 Edge-TTS
        boolean referenceAudioOmitted = candidate.voice() == null || candidate.voice().referenceAudio() == null;
        if (exists && referenceAudioOmitted) {
            String prevRef = current.roleById().get(validated.id()).voice().referenceAudio();
            if (prevRef != null && !prevRef.isBlank()) {
                validated = withReferenceAudio(validated, prevRef);
            }
        }

        List<AgentPersonaProfile> nextList = new ArrayList<>();
        if (exists) {
            for (AgentPersonaProfile role : current.orderedRoles()) {
                nextList.add(role.id().equals(validated.id()) ? validated : role);
            }
        } else {
            nextList.addAll(current.orderedRoles());
            nextList.add(validated);
        }

        RosterSnapshot next = buildSnapshot(current.maxSpeakersPerTurn(), current.baseRulesTemplate(), nextList);
        persistSnapshot(next);
        this.snapshot = next;
        return validated;
    }

    /**
     * 删除指定角色（硬锁保护：系统中至少保留 1 个 Agent 角色，防止删除清空导致服务不可用）。
     */
    public synchronized void deleteRole(String roleId) {
        String normalizedId = roleId == null ? "" : roleId.trim().toLowerCase(Locale.ROOT);
        RosterSnapshot current = this.snapshot;
        if (!current.roleById().containsKey(normalizedId)) {
            throw ApiException.notFound("角色不存在: " + normalizedId);
        }
        if (current.orderedRoles().size() <= 1) {
            throw ApiException.badRequest("至少保留 1 个 Agent 角色，无法全部删除");
        }

        List<AgentPersonaProfile> nextList = current.orderedRoles().stream()
                .filter(r -> !r.id().equals(normalizedId))
                .toList();
        RosterSnapshot next = buildSnapshot(current.maxSpeakersPerTurn(), current.baseRulesTemplate(), nextList);
        persistSnapshot(next);
        if (dataDir != null) {
            try {
                Files.deleteIfExists(dataDir.resolve("personas").resolve(normalizedId + ".txt"));
            } catch (IOException ignored) {
                // 清理孤立 txt 失败不影响主状态
            }
        }
        this.snapshot = next;
    }

    /**
     * 更新全局讨论设置（默认每轮发言人数与全体共享底线规则）。
     */
    public synchronized void updateGlobalSettings(Integer maxSpeakersPerTurn, String baseRulesTemplate) {
        RosterSnapshot current = this.snapshot;
        int nextMax = maxSpeakersPerTurn == null
                ? current.maxSpeakersPerTurn()
                : DiscussionGuardrails.clampSpeakerCount(maxSpeakersPerTurn);
        String nextRules = (baseRulesTemplate == null || baseRulesTemplate.isBlank())
                ? current.baseRulesTemplate()
                : baseRulesTemplate.trim();

        RosterSnapshot next = buildSnapshot(nextMax, nextRules, current.orderedRoles());
        persistSnapshot(next);
        this.snapshot = next;
    }

    /**
     * 为指定角色保存 5~15 秒音色克隆参考干声，并更新其 {@code voice.reference_audio} 路径。
     */
    public synchronized AgentPersonaProfile saveVoiceSample(String roleId, String originalFilename, byte[] audioBytes) {
        String normalizedId = roleId == null ? "" : roleId.trim().toLowerCase(Locale.ROOT);
        AgentPersonaProfile existing = findById(normalizedId)
                .orElseThrow(() -> ApiException.notFound("角色不存在: " + normalizedId));
        if (audioBytes == null || audioBytes.length == 0) {
            throw ApiException.badRequest("上传的参考音频不能为空");
        }
        if (audioBytes.length > MAX_VOICE_SAMPLE_BYTES) {
            throw ApiException.payloadTooLarge("参考音频大小不能超过 10 MB");
        }

        String ext = extractSafeAudioExt(originalFilename);
        String storedPath;
        if (dataDir != null) {
            try {
                Path voicesDir = dataDir.resolve("voices");
                Files.createDirectories(voicesDir);
                Path target = voicesDir.resolve(normalizedId + "." + ext);
                Files.write(target, audioBytes);
                storedPath = target.toAbsolutePath().normalize().toString();
            } catch (IOException ex) {
                throw new IllegalStateException("Failed to save voice sample for role " + normalizedId, ex);
            }
        } else {
            storedPath = "memory://voices/" + normalizedId + "." + ext;
        }

        AgentPersonaProfile updated = withReferenceAudio(existing, storedPath);
        return upsertRole(updated, false);
    }

    /**
     * 读取某角色已保存的音色克隆参考音频字节（供管理页试听）。
     */
    public Optional<Path> resolveVoiceSamplePath(String roleId) {
        return findById(roleId)
                .map(r -> r.voice().referenceAudio())
                .filter(p -> p != null && !p.isBlank() && !p.startsWith("memory://"))
                .map(Path::of)
                .filter(Files::exists);
    }

    /**
     * 一键恢复默认《头脑特工队》5 小人配置。
     */
    public synchronized List<AgentPersonaProfile> resetToDefaults() {
        RosterSnapshot defaults = loadFromClasspath(defaultClasspathRoster);
        persistSnapshot(defaults);
        this.snapshot = defaults;
        return defaults.orderedRoles();
    }

    private void seedDataDirIfNeeded() {
        if (dataDir == null) {
            return;
        }
        Path rosterFile = dataDir.resolve("roster.yml");
        if (Files.exists(rosterFile)) {
            return;
        }
        RosterSnapshot defaults = loadFromClasspath(defaultClasspathRoster);
        persistSnapshot(defaults);
    }

    private RosterSnapshot loadFromDataDir() {
        Path rosterFile = dataDir.resolve("roster.yml");
        try (InputStream in = Files.newInputStream(rosterFile)) {
            return parseRosterStream(in, relativePath -> readDataDirText(relativePath));
        } catch (IOException ex) {
            throw new IllegalStateException("Failed to load mutable roster from " + rosterFile, ex);
        }
    }

    private RosterSnapshot loadFromClasspath(String classpathPath) {
        ClassPathResource resource = new ClassPathResource(classpathPath);
        try (InputStream in = resource.getInputStream()) {
            return parseRosterStream(in, this::readClasspathText);
        } catch (IOException ex) {
            throw new IllegalStateException("Failed to load default roster from classpath: " + classpathPath, ex);
        }
    }

    @SuppressWarnings("unchecked")
    private RosterSnapshot parseRosterStream(InputStream in, TextLoader textLoader) {
        Object loaded = new Yaml().load(in);
        if (!(loaded instanceof Map<?, ?> rawRoot)) {
            throw new IllegalStateException("Invalid YAML root in roster");
        }
        Map<String, Object> root = (Map<String, Object>) rawRoot;
        int maxSpeakers = DiscussionGuardrails.clampSpeakerCount(asInt(root.get("max_speakers_per_turn"), 2));
        String baseRulesPath = asString(root.get("base_rules_file"), "agents/base-rules.txt");
        String baseRules = textLoader.load(baseRulesPath);

        Object rawRolesObj = root.get("roles");
        if (!(rawRolesObj instanceof List<?> rawRoles) || rawRoles.isEmpty()) {
            throw new IllegalStateException("Roster must define at least one role");
        }

        List<AgentPersonaProfile> list = new ArrayList<>();
        for (Object item : rawRoles) {
            if (item instanceof Map<?, ?> rawMap) {
                list.add(validateProfile(parseProfile((Map<String, Object>) rawMap, textLoader)));
            }
        }
        return buildSnapshot(maxSpeakers, baseRules, list);
    }

    @SuppressWarnings("unchecked")
    private AgentPersonaProfile parseProfile(Map<String, Object> map, TextLoader textLoader) {
        String id = asString(map.get("id"), "").toLowerCase(Locale.ROOT);
        String name = asString(map.get("name"), "");
        String promptFile = asString(map.get("prompt_file"), "");
        String personaPrompt = textLoader.load(promptFile);
        double temperature = asDouble(map.get("temperature"), 0.7);
        String defaultAsset = asString(map.get("default_asset"), HardwareAssetWhitelist.ANIM_IDLE);
        String ledColor = asString(map.get("led_color"), "#7C8CFF");
        String tone = asString(map.get("tone"), "warm");

        Map<String, Object> voiceMap = map.get("voice") instanceof Map<?, ?> vm
                ? (Map<String, Object>) vm
                : Map.of();
        VoiceProfile voice = new VoiceProfile(
                asString(voiceMap.get("voice_id"), "zh-CN-XiaoxiaoNeural"),
                asDouble(voiceMap.get("speed"), 1.0),
                asString(voiceMap.get("pitch"), "0st"),
                asString(voiceMap.get("reference_audio"), "")
        );

        return new AgentPersonaProfile(
                id, name, asStringList(map.get("aliases")), personaPrompt, temperature,
                ledColor, defaultAsset, tone, voice,
                asStringList(map.get("primary_emotions")).stream().map(s -> s.toLowerCase(Locale.ROOT)).toList(),
                asStringList(map.get("followup_ids")).stream().map(s -> s.toLowerCase(Locale.ROOT)).toList()
        );
    }

    private AgentPersonaProfile validateProfile(AgentPersonaProfile p) {
        String id = p.id() == null ? "" : p.id().trim().toLowerCase(Locale.ROOT);
        if (!SAFE_ID_PATTERN.matcher(id).matches()) {
            throw ApiException.badRequest("角色 ID 须以小写字母开头，仅含小写字母/数字/-/_，长度 2~32");
        }
        if (p.name() == null || p.name().isBlank() || p.name().trim().length() > 32) {
            throw ApiException.badRequest("角色名称不能为空且不能超过 32 字符");
        }
        if (p.personaPrompt() == null || p.personaPrompt().isBlank()) {
            throw ApiException.badRequest("角色人设 Prompt 不能为空");
        }
        if (p.temperature() < 0.0 || p.temperature() > 1.5) {
            throw ApiException.badRequest("temperature 须在 0.0 到 1.5 之间");
        }
        if (!HardwareAssetWhitelist.isAllowed(p.defaultAsset())) {
            throw ApiException.badRequest("default_asset 不在硬件白名单内: " + p.defaultAsset());
        }
        String ledColor = (p.ledColor() == null || p.ledColor().isBlank()) ? "#7C8CFF" : p.ledColor().trim();
        String tone = (p.tone() == null || p.tone().isBlank()) ? "warm" : p.tone().trim();
        VoiceProfile rawVoice = p.voice() == null ? new VoiceProfile("zh-CN-XiaoxiaoNeural", 1.0, "0st", "") : p.voice();
        double speed = Math.max(0.5, Math.min(2.0, rawVoice.speed() <= 0 ? 1.0 : rawVoice.speed()));
        VoiceProfile cleanVoice = new VoiceProfile(
                (rawVoice.voiceId() == null || rawVoice.voiceId().isBlank()) ? "zh-CN-XiaoxiaoNeural" : rawVoice.voiceId().trim(),
                speed,
                (rawVoice.pitch() == null || rawVoice.pitch().isBlank()) ? "0st" : rawVoice.pitch().trim(),
                rawVoice.referenceAudio() == null ? "" : rawVoice.referenceAudio().trim()
        );

        return new AgentPersonaProfile(
                id,
                p.name().trim(),
                cleanList(p.aliases()),
                p.personaPrompt().trim(),
                p.temperature(),
                ledColor,
                p.defaultAsset().trim(),
                tone,
                cleanVoice,
                cleanList(p.primaryEmotions()).stream().map(s -> s.toLowerCase(Locale.ROOT)).toList(),
                cleanList(p.followupIds()).stream().map(s -> s.toLowerCase(Locale.ROOT)).toList()
        );
    }

    private RosterSnapshot buildSnapshot(int maxSpeakers, String baseRules, List<AgentPersonaProfile> roles) {
        Map<String, AgentPersonaProfile> index = new LinkedHashMap<>();
        for (AgentPersonaProfile role : roles) {
            if (index.containsKey(role.id())) {
                throw new IllegalStateException("Duplicate agent role id: " + role.id());
            }
            index.put(role.id(), role);
        }
        return new RosterSnapshot(maxSpeakers, baseRules, List.copyOf(roles), Map.copyOf(index));
    }

    private void persistSnapshot(RosterSnapshot next) {
        if (dataDir == null) {
            return;
        }
        try {
            Path personasDir = dataDir.resolve("personas");
            Files.createDirectories(personasDir);
            Files.writeString(dataDir.resolve("base-rules.txt"), next.baseRulesTemplate() + "\n", StandardCharsets.UTF_8);

            List<Map<String, Object>> roleMaps = new ArrayList<>();
            for (AgentPersonaProfile role : next.orderedRoles()) {
                Files.writeString(personasDir.resolve(role.id() + ".txt"), role.personaPrompt() + "\n", StandardCharsets.UTF_8);

                Map<String, Object> voiceMap = new LinkedHashMap<>();
                voiceMap.put("voice_id", role.voice().voiceId());
                voiceMap.put("speed", role.voice().speed());
                voiceMap.put("pitch", role.voice().pitch());
                voiceMap.put("reference_audio", role.voice().referenceAudio());

                Map<String, Object> rm = new LinkedHashMap<>();
                rm.put("id", role.id());
                rm.put("name", role.name());
                rm.put("aliases", role.aliases());
                rm.put("prompt_file", "personas/" + role.id() + ".txt");
                rm.put("temperature", role.temperature());
                rm.put("led_color", role.ledColor());
                rm.put("default_asset", role.defaultAsset());
                rm.put("tone", role.tone());
                rm.put("voice", voiceMap);
                rm.put("primary_emotions", role.primaryEmotions());
                rm.put("followup_ids", role.followupIds());
                roleMaps.add(rm);
            }

            Map<String, Object> root = new LinkedHashMap<>();
            root.put("max_speakers_per_turn", next.maxSpeakersPerTurn());
            root.put("base_rules_file", "base-rules.txt");
            root.put("roles", roleMaps);

            DumperOptions options = new DumperOptions();
            options.setDefaultFlowStyle(DumperOptions.FlowStyle.BLOCK);
            options.setPrettyFlow(true);
            options.setAllowUnicode(true);
            String yamlText = new Yaml(options).dump(root);
            Files.writeString(dataDir.resolve("roster.yml"), yamlText, StandardCharsets.UTF_8);
        } catch (IOException ex) {
            throw new IllegalStateException("Failed to persist agent roster to " + dataDir, ex);
        }
    }

    private AgentPersonaProfile withReferenceAudio(AgentPersonaProfile role, String referenceAudio) {
        VoiceProfile v = role.voice();
        return new AgentPersonaProfile(
                role.id(), role.name(), role.aliases(), role.personaPrompt(), role.temperature(),
                role.ledColor(), role.defaultAsset(), role.tone(),
                new VoiceProfile(v.voiceId(), v.speed(), v.pitch(), referenceAudio),
                role.primaryEmotions(), role.followupIds()
        );
    }

    private String readDataDirText(String relativePath) {
        // 兼容 classpath 路径前缀 agents/... 或相对路径 personas/...
        String cleaned = relativePath.startsWith("agents/") ? relativePath.substring("agents/".length()) : relativePath;
        Path path = dataDir.resolve(cleaned);
        try {
            return Files.readString(path, StandardCharsets.UTF_8).trim();
        } catch (IOException ex) {
            throw new IllegalStateException("Failed to read prompt file: " + path, ex);
        }
    }

    private String readClasspathText(String path) {
        ClassPathResource resource = new ClassPathResource(path);
        try (InputStream in = resource.getInputStream()) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8).trim();
        } catch (IOException ex) {
            throw new IllegalStateException("Failed to load classpath prompt file: " + path, ex);
        }
    }

    private String extractSafeAudioExt(String filename) {
        if (filename != null && filename.contains(".")) {
            String ext = filename.substring(filename.lastIndexOf('.') + 1).trim().toLowerCase(Locale.ROOT);
            if (ALLOWED_AUDIO_EXTS.contains(ext)) {
                return ext;
            }
        }
        return "wav";
    }

    private List<String> cleanList(List<String> raw) {
        if (raw == null) {
            return List.of();
        }
        return raw.stream().filter(s -> s != null && !s.isBlank()).map(String::trim).distinct().toList();
    }

    private String asString(Object obj, String defaultValue) {
        return obj == null ? defaultValue : String.valueOf(obj).trim();
    }

    private int asInt(Object obj, int defaultValue) {
        return obj instanceof Number n ? n.intValue() : defaultValue;
    }

    private double asDouble(Object obj, double defaultValue) {
        return obj instanceof Number n ? n.doubleValue() : defaultValue;
    }

    private List<String> asStringList(Object obj) {
        if (!(obj instanceof List<?> list)) {
            return List.of();
        }
        List<String> out = new ArrayList<>(list.size());
        for (Object item : list) {
            if (item != null && !String.valueOf(item).isBlank()) {
                out.add(String.valueOf(item).trim());
            }
        }
        return List.copyOf(out);
    }

    @FunctionalInterface
    private interface TextLoader {
        String load(String path);
    }

    private record RosterSnapshot(
            int maxSpeakersPerTurn,
            String baseRulesTemplate,
            List<AgentPersonaProfile> orderedRoles,
            Map<String, AgentPersonaProfile> roleById
    ) {}
}
