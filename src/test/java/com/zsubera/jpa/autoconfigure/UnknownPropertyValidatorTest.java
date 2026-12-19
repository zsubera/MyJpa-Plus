package com.zsubera.jpa.autoconfigure;

import static org.junit.jupiter.api.Assertions.*;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.core.env.SystemEnvironmentPropertySource;
import org.springframework.mock.env.MockEnvironment;

/**
 * {@link UnknownPropertyValidator} 的单元测试：已知键放行、拼错键告警并给建议、历史别名提示弃用、
 * 环境变量形式识别、fail-on-unknown 开关。
 */
class UnknownPropertyValidatorTest {

    private final MyJpaPlusProperties properties = new MyJpaPlusProperties();

    private UnknownPropertyValidator validator(MockEnvironment env) {
        return new UnknownPropertyValidator(env, properties);
    }

    @Test
    void knownBoundKeys_noUnknown() {
        MockEnvironment env = new MockEnvironment().withProperty("myjpa-plus.query.max-results", "100")
            .withProperty("myjpa-plus.soft-delete.auto-filter", "false")
            .withProperty("myjpa-plus.encrypt.validate-on-startup", "true")
            .withProperty("myjpa-plus.schema-validation.max-warnings", "5")
            .withProperty("myjpa-plus.cache.type", "caffeine").withProperty("myjpa-plus.cache.redis.key-prefix", "app:")
            .withProperty("myjpa-plus.config-validation.enabled", "true").withProperty("myjpa-plus.dialect", "mysql");

        assertTrue(validator(env).findUnknownKeys(env).isEmpty());
    }

    @Test
    void directSystemPropertyKeys_noUnknown() {
        MockEnvironment env = new MockEnvironment().withProperty("myjpa-plus.auto-repository-base-class", "true")
            .withProperty("myjpa-plus.encrypt.pbkdf2-iterations", "100000")
            .withProperty("myjpa-plus.encrypt.require-salt", "true")
            .withProperty("myjpa-plus.encrypt.skip-salt-check", "false")
            .withProperty("myjpa-plus.mysql.use-row-alias", "true")
            .withProperty("myjpa-plus.merge.unicode-identifiers", "true")
            .withProperty("myjpa-plus.audit.stack-trace-depth", "5");

        assertTrue(validator(env).findUnknownKeys(env).isEmpty());
    }

    @Test
    void unrelatedKeys_areIgnored() {
        MockEnvironment env = new MockEnvironment().withProperty("spring.datasource.url", "jdbc:h2:mem:x")
            .withProperty("server.port", "8080").withProperty("myjpa.encrypt.key", "0123456789abcdef")
            .withProperty("myjpa-plus", "x");

        assertTrue(validator(env).findUnknownKeys(env).isEmpty());
    }

    @Test
    void typoKey_isReportedWithSuggestion() {
        MockEnvironment env = new MockEnvironment().withProperty("myjpa-plus.query.max-result", "5");

        List<String> unknown = validator(env).findUnknownKeys(env);

        assertEquals(List.of("myjpa-plus.query.max-result"), unknown);
        assertEquals("myjpa-plus.query.max-results", UnknownPropertyValidator.suggest("myjpa-plus.query.max-result"));
    }

    @Test
    void relaxedCamelCase_isRecognizedAsKnown() {
        MockEnvironment env = new MockEnvironment().withProperty("myjpa-plus.query.maxResults", "5");

        assertTrue(validator(env).findUnknownKeys(env).isEmpty());
    }

    @Test
    void legacyAlias_isNotUnknown() {
        MockEnvironment env = new MockEnvironment().withProperty("myjpa-plus.lambda-cache-size", "100");

        assertTrue(validator(env).findUnknownKeys(env).isEmpty());
    }

    @Test
    void envStyleUnknownKey_isReportedWithSuggestion() {
        MockEnvironment env = new MockEnvironment();
        env.getPropertySources().addFirst(new SystemEnvironmentPropertySource("testEnv",
            Map.of("MYJPA_PLUS_QUERY_MAX_RESULT", "5", "MYJPA_PLUS_QUERY_MAX_RESULTS", "5", "MYJPA_ENCRYPT_KEY", "k")));

        List<String> unknown = validator(env).findUnknownKeys(env);

        assertEquals(List.of("MYJPA_PLUS_QUERY_MAX_RESULT"), unknown);
        assertEquals("myjpa-plus.query.max-results", UnknownPropertyValidator.suggest("MYJPA_PLUS_QUERY_MAX_RESULT"));
    }

    @Test
    void failOnUnknownFalse_onlyWarns() {
        MockEnvironment env = new MockEnvironment().withProperty("myjpa-plus.query.max-result", "5");

        assertDoesNotThrow(() -> validator(env).validate());
    }

    @Test
    void failOnUnknownTrue_throwsIllegalState() {
        properties.getConfigValidation().setFailOnUnknown(true);
        MockEnvironment env = new MockEnvironment().withProperty("myjpa-plus.query.max-result", "5");

        IllegalStateException ex = assertThrows(IllegalStateException.class, () -> validator(env).validate());
        assertTrue(ex.getMessage().contains("myjpa-plus.query.max-result"));
    }

    @Test
    void knownKeysCoverPropertiesTreeAndExtras() {
        assertTrue(UnknownPropertyValidator.knownKeys().contains("myjpa-plus.encrypt.validate-on-startup"));
        assertTrue(UnknownPropertyValidator.knownKeys().contains("myjpa-plus.encrypt.fail-on-wiring-error"));
        assertTrue(UnknownPropertyValidator.knownKeys().contains("myjpa-plus.cache.redis.key-prefix"));
        assertTrue(UnknownPropertyValidator.knownKeys().contains("myjpa-plus.config-validation.enabled"));
        assertTrue(UnknownPropertyValidator.knownKeys().contains("myjpa-plus.config-validation.fail-on-unknown"));
        assertTrue(UnknownPropertyValidator.knownKeys().contains("myjpa-plus.query.in-clause-max-size"));
        assertTrue(UnknownPropertyValidator.knownKeys().contains("myjpa-plus.auto-repository-base-class"));
    }

    @Test
    void normalizeRelaxed_handlesCamelAndUnderscore() {
        assertEquals("myjpa-plus.query.max-results",
            UnknownPropertyValidator.normalizeRelaxed("myjpaPlus.query.maxResults"));
        assertEquals("myjpa-plus.query.max-results",
            UnknownPropertyValidator.normalizeRelaxed("myjpa_plus.query.max_results"));
    }
}
