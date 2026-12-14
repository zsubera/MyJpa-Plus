package com.zsubera.jpa.autoconfigure;

import com.zsubera.jpa.annotation.Encrypt;
import com.zsubera.jpa.converter.EncryptConverter;
import com.zsubera.jpa.exception.MyJpaPlusException;
import jakarta.persistence.Convert;
import jakarta.persistence.EntityManagerFactory;
import jakarta.persistence.metamodel.EmbeddableType;
import jakarta.persistence.metamodel.EntityType;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.InitializingBean;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.List;

/**
 * 字段加密启动校验（fail-fast）。
 *
 * <p>加密配置是"懒加载"的：缺密钥时应用能正常启动、能登录，直到第一次读写加密字段
 * 才抛出异常（且通常被上层包装成通用 500）。本校验在容器刷新阶段主动检查两件事：</p>
 *
 * <ol>
 *   <li><b>接线检查</b>：实体里标了 {@code @Encrypt} 但漏了
 *       {@code @Convert(converter = EncryptConverter.class)} 的字段——这种漏配会导致
 *       <b>明文入库</b>；默认阻止启动，可用
 *       {@code myjpa-plus.encrypt.fail-on-wiring-error=false} 降级为 ERROR 日志</li>
 *   <li><b>密钥可用性</b>：调用 {@link EncryptConverter#verifyEncryptionReady()}
 *       ——密钥存在 + 长度合法 + 加解密往返一致；失败抛异常阻止启动</li>
 * </ol>
 *
 * <p>只在实体确实使用了加密字段（存在 {@code @Encrypt} 或
 * {@code @Convert(converter = EncryptConverter.class)}）时才校验密钥，
 * 未使用加密的项目不受影响。关闭方式：{@code myjpa-plus.encrypt.validate-on-startup=false}。</p>
 *
 * <p>由 {@link MyJpaPlusAutoConfiguration} 通过 {@code @Import} 注册。</p>
 */
@ConditionalOnProperty(prefix = "myjpa-plus.encrypt", name = "validate-on-startup",
    havingValue = "true", matchIfMissing = true)
public class EncryptionStartupValidator implements InitializingBean {

    private static final Logger log = LoggerFactory.getLogger(EncryptionStartupValidator.class);

    private final MyJpaPlusProperties properties;

    private final ObjectProvider<EntityManagerFactory> entityManagerFactoryProvider;

    public EncryptionStartupValidator(MyJpaPlusProperties properties,
                                      ObjectProvider<EntityManagerFactory> entityManagerFactoryProvider) {
        this.properties = properties;
        this.entityManagerFactoryProvider = entityManagerFactoryProvider;
    }

    @Override
    public void afterPropertiesSet() {
        EntityManagerFactory emf = resolveEntityManagerFactory();
        if (emf == null) {
            // 没有 EMF 时无法判断是否使用加密（典型场景：只装配 AutoConfiguration 的测试上下文）
            log.debug("[MyJpa-Plus] EntityManagerFactory unavailable; skip encryption startup validation");
            return;
        }

        ScanResult scan = scanEntities(emf);
        if (!scan.encryptionUsed) {
            log.debug("[MyJpa-Plus] No @Encrypt fields found; skip encryption startup validation");
            return;
        }

        MyJpaPlusProperties.Encrypt encryptProps = properties.getEncrypt() != null
            ? properties.getEncrypt() : new MyJpaPlusProperties.Encrypt();

        if (!scan.wiringProblems.isEmpty()) {
            String msg = wiringErrorMessage(scan.wiringProblems);
            if (encryptProps.isFailOnWiringError()) {
                throw new IllegalStateException(msg);
            }
            log.error(msg);
        }

        try {
            EncryptConverter.verifyEncryptionReady();
        } catch (MyJpaPlusException e) {
            throw new IllegalStateException(
                "[MyJpa-Plus] Encryption startup validation failed: " + e.getMessage()
                    + " (configure MYJPA_ENCRYPT_KEY or -Dmyjpa.encrypt.key; "
                    + "to skip validation set myjpa-plus.encrypt.validate-on-startup=false)", e);
        }

        log.info("[MyJpa-Plus] Encryption startup validation passed: key ready, encrypt/decrypt round-trip OK");
    }

    private EntityManagerFactory resolveEntityManagerFactory() {
        try {
            return entityManagerFactoryProvider.getIfAvailable();
        } catch (Exception e) {
            log.debug("[MyJpa-Plus] EntityManagerFactory not resolvable for encryption scan: {}", e.getMessage());
            return null;
        }
    }

    /** 扫描结果：是否使用了加密字段 + 漏配 {@code @Convert} 的字段列表。 */
    record ScanResult(boolean encryptionUsed, List<String> wiringProblems) {
    }

    private ScanResult scanEntities(EntityManagerFactory emf) {
        List<Class<?>> classes = new ArrayList<>();
        try {
            var metamodel = emf.getMetamodel();
            if (metamodel == null) {
                return new ScanResult(false, List.of());
            }
            for (EntityType<?> type : metamodel.getEntities()) {
                classes.add(type.getJavaType());
            }
            for (EmbeddableType<?> type : metamodel.getEmbeddables()) {
                classes.add(type.getJavaType());
            }
        } catch (Exception e) {
            // 扫描失败不应让应用启动失败（例如 mock 的 EMF）
            log.debug("[MyJpa-Plus] Encryption entity scan skipped: {}", e.getMessage());
            return new ScanResult(false, List.of());
        }
        return scanClasses(classes);
    }

    /** 扫描给定实体类集合（包级可见，便于单元测试）。 */
    static ScanResult scanClasses(java.util.Collection<Class<?>> entityClasses) {
        List<String> wiring = new ArrayList<>();
        boolean[] used = {false};
        for (Class<?> javaType : entityClasses) {
            scanClass(javaType, used, wiring);
        }
        return new ScanResult(used[0], wiring);
    }

    private static void scanClass(Class<?> javaType, boolean[] used, List<String> wiring) {
        if (javaType == null) {
            return;
        }
        for (Class<?> current = javaType; current != null && current != Object.class;
             current = current.getSuperclass()) {
            for (Field field : current.getDeclaredFields()) {
                if (field.isSynthetic() || Modifier.isStatic(field.getModifiers())) {
                    continue;
                }
                boolean hasEncrypt = field.isAnnotationPresent(Encrypt.class);
                boolean hasEncryptConvert = isEncryptConverter(field);
                if (hasEncrypt || hasEncryptConvert) {
                    used[0] = true;
                }
                if (hasEncrypt && !hasEncryptConvert) {
                    wiring.add(javaType.getSimpleName() + "." + field.getName());
                }
            }
        }
    }

    /** 字段是否标注了 {@code @Convert(converter = EncryptConverter.class)}。 */
    static boolean isEncryptConverter(Field field) {
        Convert convert = field.getAnnotation(Convert.class);
        return convert != null && convert.converter() != null
            && EncryptConverter.class.isAssignableFrom(convert.converter());
    }

    private static String wiringErrorMessage(List<String> fields) {
        return "[MyJpa-Plus] @Encrypt field(s) missing @Convert(converter = EncryptConverter.class): "
            + String.join(", ", fields)
            + " — these fields would be persisted as PLAINTEXT. "
            + "Add @Convert(converter = EncryptConverter.class) to each field, "
            + "or set myjpa-plus.encrypt.fail-on-wiring-error=false to only log an error.";
    }
}
