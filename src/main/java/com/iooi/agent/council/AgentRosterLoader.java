package com.iooi.agent.council;

import com.iooi.agent.council.AgentPersonaProfile.VoiceProfile;
import com.iooi.agent.llm.HardwareAssetWhitelist;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Component;
import org.yaml.snakeyaml.Yaml;

/**
 * 零硬编码的多智能体花名册加载器（启动期读取 {@code classpath:agents/roster.yml} 并做严格配置校验）。
 *
 * <p>启动期硬校验（fail-fast）：
 * <ul>
 *   <li>角色 ID 不可为空或重复；</li>
 *   <li>每个角色的 {@code default_asset} 必须落在 {@link HardwareAssetWhitelist} 白名单内；</li>
 *   <li>每个角色的 {@code temperature} 必须在 {@code [0.0, 1.5]} 合法区间内；</li>
 *   <li>每轮最大发言人数受代码层硬上限 {@link DiscussionGuardrails#HARD_MAX_SPEAKERS} 约束。</li>
 * </ul>
 */
@Component
public class AgentRosterLoader {

    private static final String DEFAULT_ROSTER_PATH = "agents/roster.yml";

    private final int maxSpeakersPerTurn;
    private final String baseRulesTemplate;
    private final List<AgentPersonaProfile> orderedRoles;
    private final Map<String, AgentPersonaProfile> roleById;

    public AgentRosterLoader() {
        this(DEFAULT_ROSTER_PATH);
    }

    @SuppressWarnings("unchecked")
    AgentRosterLoader(String rosterClasspathPath) {
        Map<String, Object> root = loadYamlMap(rosterClasspathPath);
        int configuredMax = asInt(root.get("max_speakers_per_turn"), 2);
        this.maxSpeakersPerTurn = DiscussionGuardrails.clampSpeakerCount(configuredMax);

        String baseRulesPath = asString(root.get("base_rules_file"), "agents/base-rules.txt");
        this.baseRulesTemplate = loadClasspathText(baseRulesPath);

        Object rawRolesObj = root.get("roles");
        if (!(rawRolesObj instanceof List<?> rawRoles) || rawRoles.isEmpty()) {
            throw new IllegalStateException("agents roster must define at least one role: " + rosterClasspathPath);
        }

        List<AgentPersonaProfile> list = new ArrayList<>();
        Map<String, AgentPersonaProfile> index = new LinkedHashMap<>();

        for (Object item : rawRoles) {
            if (!(item instanceof Map<?, ?> rawMap)) {
                continue;
            }
            Map<String, Object> map = (Map<String, Object>) rawMap;
            AgentPersonaProfile profile = parseProfile(map);
            if (index.containsKey(profile.id())) {
                throw new IllegalStateException("Duplicate agent role id in roster: " + profile.id());
            }
            list.add(profile);
            index.put(profile.id(), profile);
        }

        if (list.isEmpty()) {
            throw new IllegalStateException("No valid agent roles loaded from " + rosterClasspathPath);
        }

        this.orderedRoles = List.copyOf(list);
        this.roleById = Map.copyOf(index);
    }

    public int getMaxSpeakersPerTurn() {
        return maxSpeakersPerTurn;
    }

    /**
     * 获取渲染好硬件白名单枚举的全体角色共享底线规则。
     */
    public String getRenderedBaseRules() {
        return baseRulesTemplate.replace(
                "{{allowed_assets}}",
                String.join(", ", HardwareAssetWhitelist.ORDERED_ASSETS)
        ).trim();
    }

    public List<AgentPersonaProfile> getAllRoles() {
        return orderedRoles;
    }

    public Optional<AgentPersonaProfile> findById(String roleId) {
        if (roleId == null) {
            return Optional.empty();
        }
        return Optional.ofNullable(roleById.get(roleId.trim().toLowerCase(Locale.ROOT)));
    }

    @SuppressWarnings("unchecked")
    private AgentPersonaProfile parseProfile(Map<String, Object> map) {
        String id = requireNonBlank(asString(map.get("id"), ""), "role.id").toLowerCase(Locale.ROOT);
        String name = requireNonBlank(asString(map.get("name"), ""), "role.name");
        String promptFile = requireNonBlank(asString(map.get("prompt_file"), ""), "role.prompt_file");
        String personaPrompt = loadClasspathText(promptFile);

        double temperature = asDouble(map.get("temperature"), 0.7);
        if (temperature < 0.0 || temperature > 1.5) {
            throw new IllegalStateException("Invalid temperature for role " + id + ": " + temperature);
        }

        String defaultAsset = asString(map.get("default_asset"), HardwareAssetWhitelist.ANIM_IDLE);
        if (!HardwareAssetWhitelist.isAllowed(defaultAsset)) {
            throw new IllegalStateException("Role " + id + " references non-whitelisted default_asset: " + defaultAsset);
        }

        String ledColor = asString(map.get("led_color"), "#7C8CFF");
        String tone = asString(map.get("tone"), "warm");

        Map<String, Object> voiceMap = map.get("voice") instanceof Map<?, ?> vm
                ? (Map<String, Object>) vm
                : Map.of();
        VoiceProfile voice = new VoiceProfile(
                asString(voiceMap.get("voice_id"), "zh_female_neutral"),
                asDouble(voiceMap.get("speed"), 1.0),
                asString(voiceMap.get("pitch"), "0st")
        );

        List<String> aliases = asStringList(map.get("aliases"));
        List<String> primaryEmotions = asStringList(map.get("primary_emotions")).stream()
                .map(s -> s.toLowerCase(Locale.ROOT))
                .toList();
        List<String> followupIds = asStringList(map.get("followup_ids")).stream()
                .map(s -> s.toLowerCase(Locale.ROOT))
                .toList();

        return new AgentPersonaProfile(
                id, name, aliases, personaPrompt, temperature,
                ledColor, defaultAsset, tone, voice, primaryEmotions, followupIds
        );
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> loadYamlMap(String path) {
        ClassPathResource resource = new ClassPathResource(path);
        try (InputStream in = resource.getInputStream()) {
            Object loaded = new Yaml().load(in);
            if (!(loaded instanceof Map<?, ?> map)) {
                throw new IllegalStateException("Invalid YAML root in " + path);
            }
            return (Map<String, Object>) map;
        } catch (IOException ex) {
            throw new IllegalStateException("Failed to load agent roster YAML: " + path, ex);
        }
    }

    private String loadClasspathText(String path) {
        ClassPathResource resource = new ClassPathResource(path);
        try (InputStream in = resource.getInputStream()) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8).trim();
        } catch (IOException ex) {
            throw new IllegalStateException("Failed to load agent prompt file: " + path, ex);
        }
    }

    private String requireNonBlank(String value, String field) {
        if (value == null || value.isBlank()) {
            throw new IllegalStateException("Missing required roster field: " + field);
        }
        return value.trim();
    }

    private String asString(Object obj, String defaultValue) {
        return obj == null ? defaultValue : String.valueOf(obj).trim();
    }

    private int asInt(Object obj, int defaultValue) {
        if (obj instanceof Number n) {
            return n.intValue();
        }
        return defaultValue;
    }

    private double asDouble(Object obj, double defaultValue) {
        if (obj instanceof Number n) {
            return n.doubleValue();
        }
        return defaultValue;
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
}
