package com.zsubera.jpa.autoconfigure;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.zsubera.jpa.annotation.Encrypt;
import com.zsubera.jpa.converter.EncryptConverter;
import jakarta.persistence.Convert;
import jakarta.persistence.EntityManagerFactory;
import jakarta.persistence.metamodel.EntityType;
import jakarta.persistence.metamodel.Metamodel;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 启动期加密校验测试：@Encrypt 漏配 @Convert 的接线检查、密钥可用性 fail-fast、未使用加密时不干扰。
 */
class EncryptionStartupValidatorTest {

    private static final String TEST_KEY = "1234567890123456";

    // ---------- 测试用实体（仅用于注解扫描，不建表） ----------

    static class PlainEntity {
        private String name;
    }

    static class EncryptOnlyEntity {
        @Encrypt
        private String phone;
    }

    static class ConvertOnlyEntity {
        @Convert(converter = EncryptConverter.class)
        private String phone;
    }

    static class CorrectEntity {
        @Encrypt
        @Convert(converter = EncryptConverter.class)
        private String phone;
    }

    static class SubEntity extends CorrectEntity {
        @Encrypt
        private String email;
    }

    @BeforeEach
    void setUp() {
        System.setProperty("myjpa.encrypt.key", TEST_KEY);
        System.setProperty("myjpa.encrypt.salt", "test-salt-value");
        EncryptConverter.clearCaches();
    }

    @AfterEach
    void tearDown() {
        System.clearProperty("myjpa.encrypt.key");
        System.clearProperty("myjpa.encrypt.salt");
        EncryptConverter.clearCaches();
    }

    // ---------- 扫描逻辑 ----------

    @Test
    void encryptWithoutConvertIsReportedAsWiringProblem() {
        EncryptionStartupValidator.ScanResult result =
            EncryptionStartupValidator.scanClasses(List.of(EncryptOnlyEntity.class));
        assertTrue(result.encryptionUsed());
        assertEquals(List.of("EncryptOnlyEntity.phone"), result.wiringProblems());
    }

    @Test
    void encryptWithConvertHasNoWiringProblem() {
        EncryptionStartupValidator.ScanResult result =
            EncryptionStartupValidator.scanClasses(List.of(CorrectEntity.class));
        assertTrue(result.encryptionUsed());
        assertTrue(result.wiringProblems().isEmpty());
    }

    @Test
    void convertOnlyCountsAsEncryptionInUse() {
        EncryptionStartupValidator.ScanResult result =
            EncryptionStartupValidator.scanClasses(List.of(ConvertOnlyEntity.class));
        assertTrue(result.encryptionUsed());
        assertTrue(result.wiringProblems().isEmpty());
    }

    @Test
    void entityWithoutEncryptionIsNotReported() {
        EncryptionStartupValidator.ScanResult result =
            EncryptionStartupValidator.scanClasses(List.of(PlainEntity.class));
        assertFalse(result.encryptionUsed());
        assertTrue(result.wiringProblems().isEmpty());
    }

    @Test
    void inheritedEncryptFieldIsScanned() {
        EncryptionStartupValidator.ScanResult result =
            EncryptionStartupValidator.scanClasses(List.of(SubEntity.class));
        assertTrue(result.encryptionUsed());
        assertEquals(List.of("SubEntity.email"), result.wiringProblems());
    }

    // ---------- afterPropertiesSet 行为 ----------

    @Test
    void passesWhenEncryptionUsedAndKeyValid() {
        EncryptionStartupValidator validator = validatorFor(CorrectEntity.class);
        assertDoesNotThrow(validator::afterPropertiesSet);
    }

    @Test
    void failsFastWhenEncryptFieldMissingConvert() {
        EncryptionStartupValidator validator = validatorFor(EncryptOnlyEntity.class);
        IllegalStateException ex = assertThrows(IllegalStateException.class, validator::afterPropertiesSet);
        assertTrue(ex.getMessage().contains("missing @Convert"), ex.getMessage());
        assertTrue(ex.getMessage().contains("EncryptOnlyEntity.phone"), ex.getMessage());
    }

    @Test
    void wiringProblemOnlyLogsWhenFailOnWiringErrorDisabled() {
        EncryptionStartupValidator validator =
            new EncryptionStartupValidator(propsWithFailOnWiringError(false), providerOf(emfWith(EncryptOnlyEntity.class)));
        assertDoesNotThrow(validator::afterPropertiesSet);
    }

    /** 缺密钥场景依赖环境里没有 MYJPA_ENCRYPT_KEY（进程内无法清除环境变量）。 */
    private static void assumeNoKeyEnv() {
        String env = System.getenv("MYJPA_ENCRYPT_KEY");
        Assumptions.assumeTrue(env == null || env.isBlank(),
            "MYJPA_ENCRYPT_KEY 环境变量已设置，无法测试缺密钥路径");
    }

    @Test
    void failsFastWhenKeyMissingAndEncryptionUsed() {
        assumeNoKeyEnv();
        System.clearProperty("myjpa.encrypt.key");
        EncryptConverter.clearCaches();
        EncryptionStartupValidator validator = validatorFor(CorrectEntity.class);
        IllegalStateException ex = assertThrows(IllegalStateException.class, validator::afterPropertiesSet);
        assertTrue(ex.getMessage().contains("Encryption startup validation failed"), ex.getMessage());
    }

    @Test
    void skipsWhenNoEncryptedEntityEvenWithoutKey() {
        assumeNoKeyEnv();
        System.clearProperty("myjpa.encrypt.key");
        EncryptConverter.clearCaches();
        EncryptionStartupValidator validator = validatorFor(PlainEntity.class);
        assertDoesNotThrow(validator::afterPropertiesSet);
    }

    @Test
    void skipsWhenEntityManagerFactoryUnavailable() {
        assumeNoKeyEnv();
        System.clearProperty("myjpa.encrypt.key");
        EncryptConverter.clearCaches();
        EncryptionStartupValidator validator = new EncryptionStartupValidator(new MyJpaPlusProperties(), providerOf(null));
        assertDoesNotThrow(validator::afterPropertiesSet);
    }

    // ---------- helpers ----------

    private MyJpaPlusProperties propsWithFailOnWiringError(boolean failOnWiringError) {
        MyJpaPlusProperties props = new MyJpaPlusProperties();
        props.getEncrypt().setFailOnWiringError(failOnWiringError);
        return props;
    }

    private EncryptionStartupValidator validatorFor(Class<?>... entityClasses) {
        return new EncryptionStartupValidator(new MyJpaPlusProperties(), providerOf(emfWith(entityClasses)));
    }

    private EntityManagerFactory emfWith(Class<?>... entityClasses) {
        EntityManagerFactory emf = mock(EntityManagerFactory.class);
        Metamodel metamodel = mock(Metamodel.class);
        when(emf.getMetamodel()).thenReturn(metamodel);
        @SuppressWarnings({"unchecked", "rawtypes"})
        Set<EntityType<?>> entityTypes = Arrays.stream(entityClasses)
            .map(c -> {
                EntityType<?> type = mock(EntityType.class);
                when(type.getJavaType()).thenReturn((Class) c);
                return type;
            })
            .collect(Collectors.toSet());
        when(metamodel.getEntities()).thenReturn(entityTypes);
        when(metamodel.getEmbeddables()).thenReturn(Collections.emptySet());
        return emf;
    }

    @SuppressWarnings("unchecked")
    private ObjectProvider<EntityManagerFactory> providerOf(EntityManagerFactory emf) {
        ObjectProvider<EntityManagerFactory> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(emf);
        return provider;
    }
}
