package com.zsubera.jpa.converter;

import static org.junit.jupiter.api.Assertions.*;

import com.zsubera.jpa.exception.MyJpaPlusException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * 字段加密链路的启动可用性校验与空值边界测试。
 */
class EncryptConverterStartupReadinessTest {

    private static final String TEST_KEY = "1234567890123456";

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

    @Test
    void verifyEncryptionReadySucceedsWithValidKey() {
        assertDoesNotThrow(EncryptConverter::verifyEncryptionReady);
    }

    /**
     * 密钥缺失场景依赖环境里没有 MYJPA_ENCRYPT_KEY（框架优先读环境变量，进程内无法清除）。
     * 若运行环境自带该变量则跳过，避免误报。
     */
    private static void assumeNoKeyEnv() {
        String env = System.getenv("MYJPA_ENCRYPT_KEY");
        Assumptions.assumeTrue(env == null || env.isBlank(),
            "MYJPA_ENCRYPT_KEY 环境变量已设置，无法测试缺密钥路径");
    }

    @Test
    void verifyEncryptionReadyThrowsWhenKeyMissing() {
        assumeNoKeyEnv();
        System.clearProperty("myjpa.encrypt.key");
        EncryptConverter.clearCaches();
        assertThrows(MyJpaPlusException.class, EncryptConverter::verifyEncryptionReady);
    }

    @Test
    void verifyEncryptionReadyThrowsWhenKeyTooShort() {
        System.setProperty("myjpa.encrypt.key", "short");
        EncryptConverter.clearCaches();
        assertThrows(MyJpaPlusException.class, EncryptConverter::verifyEncryptionReady);
    }

    @Test
    void legacyPlainEmptyStringIsReturnedAsEmptyInsteadOfThrowing() {
        // 历史库里可能存着未加密时代的明文空串；以前会按密文解码抛
        // "encrypted data too short (0 bytes)"，现在原样返回 ""
        EncryptConverter converter = new EncryptConverter();
        assertEquals("", converter.convertToEntityAttribute(""));
        assertNull(converter.convertToEntityAttribute(null));
    }

    @Test
    void encryptedEmptyStringStillRoundTrips() {
        EncryptConverter converter = new EncryptConverter();
        String encrypted = converter.convertToDatabaseColumn("");
        assertNotNull(encrypted);
        assertEquals("", converter.convertToEntityAttribute(encrypted));
    }

    @Test
    void minCiphertextLengthMatchesEmptyStringCiphertext() {
        EncryptConverter converter = new EncryptConverter();
        String encrypted = converter.convertToDatabaseColumn("");
        assertEquals(EncryptConverter.MIN_CIPHERTEXT_LENGTH, encrypted.length());
        assertEquals(43, EncryptConverter.MIN_CIPHERTEXT_LENGTH);
    }

    @Test
    void requiredColumnLengthMatchesFormula() {
        // 3 + 4 * ceil((bytes + 28) / 3)
        assertEquals(43, EncryptConverter.requiredColumnLength(0));
        assertEquals(55, EncryptConverter.requiredColumnLength(11));   // 手机号 11 位
        assertEquals(67, EncryptConverter.requiredColumnLength(20));
        assertEquals(175, EncryptConverter.requiredColumnLength(100));
        assertTrue(EncryptConverter.requiredColumnLength(11) >= EncryptConverter.MIN_CIPHERTEXT_LENGTH);
    }

    @Test
    void requiredColumnLengthRejectsNegativeBytes() {
        assertThrows(IllegalArgumentException.class, () -> EncryptConverter.requiredColumnLength(-1));
    }
}
