package com.zsubera.jpa.autoconfigure;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.InitializingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.EnumerablePropertySource;
import org.springframework.core.env.PropertySource;

/**
 * 启动期校验 {@code myjpa-plus.*} 配置键：拼错或已废弃的键不再被静默忽略。
 *
 * <p>
 * 合法键集合 = {@link MyJpaPlusProperties} 绑定属性（反射展开）+ 直接读系统属性/条件注解的键
 * （{@link #EXTRA_KEYS}）+ 历史别名（{@link #LEGACY_ALIASES}，命中时提示弃用而非报未知）。
 * </p>
 *
 * <p>
 * 发现未知键时默认只 WARN 并给出拼写建议（最多输出 20 条）；
 * {@code myjpa-plus.config-validation.fail-on-unknown=true} 时汇总抛出
 * {@link IllegalStateException} 阻止启动。关闭校验：{@code myjpa-plus.config-validation.enabled=false}。
 * </p>
 *
 * <p>
 * 由 {@link MyJpaPlusAutoConfiguration} 通过 {@code @Import} 注册。
 * </p>
 */
@ConditionalOnProperty(prefix = "myjpa-plus.config-validation", name = "enabled", havingValue = "true",
    matchIfMissing = true)
public class UnknownPropertyValidator implements InitializingBean {

    private static final Logger log = LoggerFactory.getLogger(UnknownPropertyValidator.class);

    private static final String PREFIX = "myjpa-plus.";

    private static final String ENV_PREFIX = "MYJPA_PLUS_";

    private static final int MAX_WARNINGS = 20;

    /**
     * 直接读系统属性/环境变量或由条件注解使用、未绑定在 {@link MyJpaPlusProperties} 上的键。
     */
    private static final Set<String> EXTRA_KEYS = Set.of("myjpa-plus.auto-repository-base-class",
        "myjpa-plus.encrypt.pbkdf2-iterations", "myjpa-plus.encrypt.require-salt", "myjpa-plus.encrypt.skip-salt-check",
        "myjpa-plus.mysql.use-row-alias", "myjpa-plus.merge.unicode-identifiers", "myjpa-plus.audit.stack-trace-depth");

    /**
     * 历史别名：旧键 → 新键（命中时提示已弃用，不视为未知键）。
     */
    private static final Map<String,
        String> LEGACY_ALIASES = Map.of("myjpa-plus.lambda-cache-size", "myjpa-plus.query.lambda-cache-size",
            "myjpa-plus.in-clause-max-size", "myjpa-plus.query.in-clause-max-size", "myjpa-plus.in-clause-hard-limit",
            "myjpa-plus.query.in-clause-hard-limit", "myjpa-plus.in-clause.max-size",
            "myjpa-plus.query.in-clause-max-size", "myjpa-plus.in-clause.hard-limit",
            "myjpa-plus.query.in-clause-hard-limit");

    /** 全部合法规范键（绑定属性 + 直接读取键）。 */
    private static final Set<String> KNOWN_KEYS = buildKnownKeys();

    /** 环境变量形式（MYJPA_PLUS_*）→ 规范键。 */
    private static final Map<String, String> ENV_FORM_INDEX = buildEnvFormIndex();

    private final ConfigurableEnvironment environment;

    private final MyJpaPlusProperties properties;

    public UnknownPropertyValidator(ConfigurableEnvironment environment, MyJpaPlusProperties properties) {
        this.environment = environment;
        this.properties = properties;
    }

    @Override
    public void afterPropertiesSet() {
        validate();
    }

    /**
     * 执行校验：未知键 WARN（带拼写建议）；{@code fail-on-unknown=true} 时抛 {@link IllegalStateException}。
     */
    void validate() {
        List<String> unknownKeys = findUnknownKeys(environment);
        if (unknownKeys.isEmpty()) {
            return;
        }
        int warned = 0;
        for (String key : unknownKeys) {
            if (warned++ >= MAX_WARNINGS) {
                log.warn("... and {} more unknown MyJpa-Plus configuration keys", unknownKeys.size() - MAX_WARNINGS);
                break;
            }
            String suggestion = suggest(key);
            if (suggestion != null) {
                log.warn("Unknown MyJpa-Plus configuration key '{}' — did you mean '{}'? "
                    + "Set myjpa-plus.config-validation.enabled=false to disable this check.", key, suggestion);
            } else {
                log.warn("Unknown MyJpa-Plus configuration key '{}'. "
                    + "Set myjpa-plus.config-validation.enabled=false to disable this check.", key);
            }
        }
        if (properties.getConfigValidation().isFailOnUnknown()) {
            throw new IllegalStateException("Unknown MyJpa-Plus configuration keys: " + unknownKeys
                + ". Fix the spelling or set myjpa-plus.config-validation.fail-on-unknown=false to only log warnings.");
        }
    }

    /**
     * 返回配置中所有未识别的 {@code myjpa-plus} 键（规范形式；环境变量形式保持原样）。
     */
    List<String> findUnknownKeys(ConfigurableEnvironment env) {
        Set<String> unknown = new LinkedHashSet<>();
        for (PropertySource<?> propertySource : env.getPropertySources()) {
            if (!(propertySource instanceof EnumerablePropertySource<?> enumerable)) {
                continue;
            }
            for (String name : enumerable.getPropertyNames()) {
                classifyAndCollect(name, unknown);
            }
        }
        return new ArrayList<>(unknown);
    }

    private static void classifyAndCollect(String name, Set<String> unknown) {
        if (isEnvStyleKey(name)) {
            String envForm = name.toUpperCase(Locale.ROOT);
            if (!envForm.startsWith(ENV_PREFIX)) {
                return;
            }
            String canonical = ENV_FORM_INDEX.get(envForm);
            if (canonical == null) {
                unknown.add(name);
            } else if (LEGACY_ALIASES.containsKey(canonical)) {
                log.warn("Deprecated MyJpa-Plus configuration key '{}' — use '{}' instead.", name,
                    LEGACY_ALIASES.get(canonical));
            }
            return;
        }
        String candidate = normalizeRelaxed(name);
        if (!candidate.startsWith(PREFIX)) {
            return;
        }
        if (KNOWN_KEYS.contains(candidate)) {
            return;
        }
        String replacement = LEGACY_ALIASES.get(candidate);
        if (replacement != null) {
            log.warn("Deprecated MyJpa-Plus configuration key '{}' — use '{}' instead.", name, replacement);
            return;
        }
        unknown.add(candidate);
    }

    /**
     * 把松散写法（camelCase / 下划线）归一为 kebab-case 规范键。
     */
    static String normalizeRelaxed(String name) {
        StringBuilder sb = new StringBuilder(name.length() + 4);
        for (int i = 0; i < name.length(); i++) {
            char c = name.charAt(i);
            if (Character.isUpperCase(c)) {
                if (sb.length() > 0 && sb.charAt(sb.length() - 1) != '.' && sb.charAt(sb.length() - 1) != '-') {
                    sb.append('-');
                }
                sb.append(Character.toLowerCase(c));
            } else if (c == '_') {
                sb.append('-');
            } else {
                sb.append(c);
            }
        }
        return sb.toString().toLowerCase(Locale.ROOT);
    }

    /**
     * 为未知键给出最相近的合法键建议（编辑距离 &lt;= 3，否则返回 null）。
     */
    static String suggest(String key) {
        if (isEnvStyleKey(key)) {
            String envForm = key.toUpperCase(Locale.ROOT);
            String bestEnv = null;
            int bestDistance = 4;
            for (String knownEnv : ENV_FORM_INDEX.keySet()) {
                int distance = levenshtein(envForm, knownEnv);
                if (distance < bestDistance) {
                    bestDistance = distance;
                    bestEnv = knownEnv;
                }
            }
            return bestEnv == null ? null : ENV_FORM_INDEX.get(bestEnv);
        }
        String best = null;
        int bestDistance = 4;
        for (String known : KNOWN_KEYS) {
            int distance = levenshtein(key, known);
            if (distance < bestDistance) {
                bestDistance = distance;
                best = known;
            }
        }
        return best;
    }

    static Set<String> knownKeys() {
        return KNOWN_KEYS;
    }

    private static boolean isEnvStyleKey(String name) {
        return name.indexOf('.') < 0 && name.indexOf('_') >= 0 && name.equals(name.toUpperCase(Locale.ROOT));
    }

    private static Set<String> buildKnownKeys() {
        Set<String> keys = new LinkedHashSet<>();
        collectPropertyKeys(MyJpaPlusProperties.class, "myjpa-plus", keys);
        keys.addAll(EXTRA_KEYS);
        return Collections.unmodifiableSet(keys);
    }

    private static void collectPropertyKeys(Class<?> type, String prefix, Set<String> keys) {
        for (Field field : type.getDeclaredFields()) {
            int modifiers = field.getModifiers();
            if (Modifier.isStatic(modifiers) || field.isSynthetic()) {
                continue;
            }
            String key = prefix + "." + kebabCase(field.getName());
            if (isNestedConfigType(field.getType())) {
                collectPropertyKeys(field.getType(), key, keys);
            } else {
                keys.add(key);
            }
        }
    }

    private static boolean isNestedConfigType(Class<?> type) {
        return !type.isEnum() && !type.isPrimitive() && type.getEnclosingClass() != null
            && Modifier.isStatic(type.getModifiers()) && type.getName().startsWith(MyJpaPlusProperties.class.getName());
    }

    private static String kebabCase(String name) {
        StringBuilder sb = new StringBuilder(name.length() + 4);
        for (int i = 0; i < name.length(); i++) {
            char c = name.charAt(i);
            if (Character.isUpperCase(c)) {
                if (sb.length() > 0) {
                    sb.append('-');
                }
                sb.append(Character.toLowerCase(c));
            } else {
                sb.append(c);
            }
        }
        return sb.toString();
    }

    private static Map<String, String> buildEnvFormIndex() {
        Map<String, String> index = new LinkedHashMap<>();
        Set<String> all = new LinkedHashSet<>(KNOWN_KEYS);
        all.addAll(LEGACY_ALIASES.keySet());
        for (String key : all) {
            index.put(key.toUpperCase(Locale.ROOT).replace('.', '_').replace('-', '_'), key);
        }
        return Collections.unmodifiableMap(index);
    }

    private static int levenshtein(String a, String b) {
        int[] previous = new int[b.length() + 1];
        int[] current = new int[b.length() + 1];
        for (int j = 0; j <= b.length(); j++) {
            previous[j] = j;
        }
        for (int i = 1; i <= a.length(); i++) {
            current[0] = i;
            for (int j = 1; j <= b.length(); j++) {
                int cost = a.charAt(i - 1) == b.charAt(j - 1) ? 0 : 1;
                current[j] = Math.min(Math.min(current[j - 1] + 1, previous[j] + 1), previous[j - 1] + cost);
            }
            int[] tmp = previous;
            previous = current;
            current = tmp;
        }
        return previous[b.length()];
    }
}
