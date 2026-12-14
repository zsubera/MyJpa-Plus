package com.zsubera.jpa.autoconfigure;

import com.zsubera.jpa.annotation.Encrypt;
import com.zsubera.jpa.converter.EncryptConverter;
import jakarta.persistence.Convert;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import jakarta.persistence.Table;
import jakarta.persistence.metamodel.EntityType;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.SmartLifecycle;

import java.lang.reflect.Field;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * 实体字段 vs 数据库列一致性校验（启动期，只告警不阻断）。
 *
 * <p>JPA 的 {@code persist} 会把实体里所有可空字段显式写进 INSERT（包括 {@code null}），
 * 因此当数据库列是 {@code NOT NULL DEFAULT 'x'}、而实体字段既没 {@code nullable=false}
 * 也没默认值时，插入会直接抛 {@code Column 'x' cannot be null}——这个错误在运行时才出现，
 * 排查成本高。本校验在启动时比对这些差异并输出明确告警。</p>
 *
 * <p>加密字段（{@code @Encrypt} / {@code @Convert(converter = EncryptConverter.class)}）
 * 额外校验两项：</p>
 * <ul>
 *   <li>列必须允许 NULL（未设置时会写 NULL）</li>
 *   <li>列宽必须能放下密文：最小 {@link EncryptConverter#MIN_CIPHERTEXT_LENGTH}（43 字符，
 *       即空明文加密后的 {@code v1:...}），否则即使空值写入也会 Data too long</li>
 * </ul>
 *
 * <p>由 {@link MyJpaPlusAutoConfiguration} 通过 {@code @Import} 注册；
 * 关闭方式：{@code myjpa-plus.schema-validation.enabled=false}。</p>
 */
@ConditionalOnProperty(prefix = "myjpa-plus", name = "schema-validation.enabled",
    havingValue = "true", matchIfMissing = true)
public class EntityColumnConsistencyChecker implements SmartLifecycle {

    private static final Logger log = LoggerFactory.getLogger(EntityColumnConsistencyChecker.class);

    @PersistenceContext
    private EntityManager entityManager;

    /** 最多输出多少条告警，避免刷屏。 */
    @Value("${myjpa-plus.schema-validation.max-warnings:20}")
    private int maxWarnings;

    /**
     * 加密字段列宽的建议下限（字符）：小于此值只能存放极短明文。
     * 计算方式见 {@link EncryptConverter#requiredColumnLength(int)}。
     */
    private static final int RECOMMENDED_ENCRYPTED_COLUMN_LENGTH = 64;

    private volatile boolean running;

    @Override
    public void start() {
        running = true;
        try {
            List<String> problems = check();
            if (problems.isEmpty()) {
                log.info("[MyJpa-Plus] 实体字段与数据库列一致性校验通过");
                return;
            }
            log.warn("[MyJpa-Plus] 发现 {} 处实体字段与数据库列不一致（插入时可能报 Column cannot be null）：", problems.size());
            problems.stream().limit(Math.max(1, maxWarnings)).forEach(p -> log.warn("  - {}", p));
            if (problems.size() > maxWarnings) {
                log.warn("  ... 其余 {} 条已省略（可用 myjpa-plus.schema-validation.max-warnings 调整）",
                    problems.size() - maxWarnings);
            }
        } catch (Exception e) {
            log.debug("[MyJpa-Plus] 一致性校验跳过: {}", e.getMessage());
        }
    }

    private List<String> check() {
        List<String> problems = new ArrayList<>();
        entityManager.unwrap(org.hibernate.Session.class).doWork(connection ->
            compare(connection, problems));
        return problems;
    }

    private void compare(Connection connection, List<String> problems) throws SQLException {
        DatabaseMetaData meta = connection.getMetaData();
        String catalog = safeCatalog(connection);
        for (EntityType<?> type : entityManager.getMetamodel().getEntities()) {
            Class<?> javaType = type.getJavaType();
            Table table = javaType.getAnnotation(Table.class);
            String tableName = (table != null && !table.name().isBlank()) ? table.name() : javaType.getSimpleName();
            List<String> columns = readColumns(meta, catalog, tableName);
            if (columns.isEmpty()) {
                continue; // 表不存在（如未迁移），跳过
            }
            for (Class<?> current = javaType; current != null && current != Object.class; current = current.getSuperclass()) {
                for (Field field : current.getDeclaredFields()) {
                    if (field.isSynthetic() || java.lang.reflect.Modifier.isStatic(field.getModifiers())) {
                        continue;
                    }
                    if (isJpaRelation(field)) {
                        continue; // @ManyToOne/@OneToMany/@Embedded 等不在本校验范围
                    }
                    jakarta.persistence.Column col = field.getAnnotation(jakarta.persistence.Column.class);
                    if (isAutoPopulated(field)) {
                        continue; // @CreationTimestamp/@UpdateTimestamp/审计注解由框架自动填值
                    }
                    if (field.isAnnotationPresent(jakarta.persistence.Id.class)
                        || field.isAnnotationPresent(jakarta.persistence.EmbeddedId.class)) {
                        continue; // 主键由 @GeneratedValue 或调用方赋值
                    }
                    String columnName = (col != null && !col.name().isBlank()) ? col.name() : toSnake(field.getName());
                    ColumnInfo info = readColumn(meta, catalog, tableName, columnName);
                    if (info == null) {
                        continue;
                    }
                    String fieldRef = javaType.getSimpleName() + "." + field.getName()
                        + " 对应列 " + tableName + "." + columnName;
                    if (isEncryptedField(field)) {
                        checkEncryptedColumn(fieldRef, info, problems);
                        continue;
                    }
                    if (info.nullable) {
                        continue;
                    }
                    // 注意：MySQL 里 DEFAULT '' 与"无默认值"在 JDBC 元数据中都可能是空串/null，
                    // 无法区分。因此只要列是 NOT NULL，就按"插入时不应写 NULL"来校验。
                    boolean hasJavaDefault = field.getType().isPrimitive()
                        || hasDefaultValue(javaType, field);
                    boolean declaredNotNull = col != null && !col.nullable();
                    if (!hasJavaDefault && !declaredNotNull) {
                        problems.add(fieldRef + " 为 NOT NULL，"
                            + "但实体字段无默认值且未标 nullable=false；"
                            + "插入时 Hibernate 会显式写 NULL 导致失败");
                    }
                }
            }
        }
    }

    /** 字段是否是加密字段：标了 {@code @Encrypt}，或标了 {@code @Convert(converter = EncryptConverter.class)}。 */
    private boolean isEncryptedField(Field field) {
        if (field.isAnnotationPresent(Encrypt.class)) {
            return true;
        }
        Convert convert = field.getAnnotation(Convert.class);
        return convert != null && convert.converter() != null
            && EncryptConverter.class.isAssignableFrom(convert.converter());
    }

    /**
     * 加密字段的列检查。
     *
     * <ul>
     *   <li>列必须允许 NULL：实体字段未设置时（null）Hibernate 会写 NULL，NOT NULL 列直接失败</li>
     *   <li>列宽必须 ≥ {@link EncryptConverter#MIN_CIPHERTEXT_LENGTH}（43）：这是空明文密文的长度，
     *       小于它的列连"{@code null} 改成空串"都会 Data too long；
     *       小于建议值（64）时给出提示，避免只能存极短明文</li>
     * </ul>
     */
    private void checkEncryptedColumn(String fieldRef, ColumnInfo info, List<String> problems) {
        if (!info.nullable) {
            problems.add(fieldRef + " 为 NOT NULL，但这是加密字段：未设置值时 Hibernate 会写 NULL，"
                + "请将列改为可空（NULL）");
        }
        int length = info.length;
        if (length > 0 && length < EncryptConverter.MIN_CIPHERTEXT_LENGTH) {
            problems.add(fieldRef + " 列宽仅 " + length + "，小于密文最小长度 "
                + EncryptConverter.MIN_CIPHERTEXT_LENGTH
                + "（空明文密文即为 v1: + base64(12字节IV+16字节Tag)）；写入必然 Data too long，请扩宽列");
        } else if (length > 0 && length < RECOMMENDED_ENCRYPTED_COLUMN_LENGTH) {
            problems.add(fieldRef + " 列宽仅 " + length + "，只能存很短的明文；建议 ≥ 128"
                + "（按明文长度用 EncryptConverter.requiredColumnLength(明文字节数) 估算）");
        }
    }

    /** 判断是否为 JPA 关联/嵌入字段（这些字段的列由关联映射决定，不做本校验）。 */
    private boolean isJpaRelation(Field field) {
        return field.isAnnotationPresent(jakarta.persistence.ManyToOne.class)
            || field.isAnnotationPresent(jakarta.persistence.OneToMany.class)
            || field.isAnnotationPresent(jakarta.persistence.OneToOne.class)
            || field.isAnnotationPresent(jakarta.persistence.ManyToMany.class)
            || field.isAnnotationPresent(jakarta.persistence.Embedded.class)
            || field.isAnnotationPresent(jakarta.persistence.EmbeddedId.class)
            || field.isAnnotationPresent(jakarta.persistence.Transient.class);
    }

    /**
     * 判断字段是否由 Hibernate/Spring Data 自动填值，避免对 {@code created_at} 这类列误报。
     */
    private boolean isAutoPopulated(Field field) {
        for (java.lang.annotation.Annotation ann : field.getAnnotations()) {
            String name = ann.annotationType().getSimpleName();
            if ("CreationTimestamp".equals(name) || "UpdateTimestamp".equals(name)
                || "CreatedDate".equals(name) || "LastModifiedDate".equals(name)
                || "CreatedBy".equals(name) || "LastModifiedBy".equals(name)
                || "Generated".equals(name) || "Version".equals(name)) {
                return true;
            }
        }
        return false;
    }

    /**
     * 通过反射创建一个实例判断字段是否真的有非 null 初始值。
     *
     * <p>注意不能只看 {@code value != null}：{@code private String x = ""} 的初始值是空串，
     * 对"避免写 NULL"来说同样有效。</p>
     */
    private boolean hasDefaultValue(Class<?> javaType, Field field) {
        try {
            java.lang.reflect.Constructor<?> ctor = javaType.getDeclaredConstructor();
            ctor.setAccessible(true);
            Object instance = ctor.newInstance();
            field.setAccessible(true);
            return field.get(instance) != null;
        } catch (Exception e) {
            // 无法实例化（如抽象/复杂构造器）时按"有默认值"处理，避免噪音
            return true;
        }
    }

    private List<String> readColumns(DatabaseMetaData meta, String catalog, String table) throws SQLException {
        List<String> out = new ArrayList<>();
        try (ResultSet rs = meta.getColumns(catalog, null, table, "%")) {
            while (rs.next()) {
                out.add(rs.getString("COLUMN_NAME"));
            }
        }
        return out;
    }

    private ColumnInfo readColumn(DatabaseMetaData meta, String catalog, String table, String column)
        throws SQLException {
        // 注意：getColumns 的 columnNamePattern 是 LIKE 模式，下划线 "_" 是单字符通配符，
        // 直接传 "last_login_ip" 会匹配错位。统一用 "%" 拉全表再自行比对。
        try (ResultSet rs = meta.getColumns(catalog, null, table, "%")) {
            while (rs.next()) {
                if (!column.equalsIgnoreCase(rs.getString("COLUMN_NAME"))) {
                    continue;
                }
                return new ColumnInfo(rs.getInt("NULLABLE") != DatabaseMetaData.columnNoNulls,
                    rs.getString("COLUMN_DEF"), rs.getInt("COLUMN_SIZE"));
            }
        }
        return null;
    }

    private String safeCatalog(Connection connection) {
        try {
            return connection.getCatalog();
        } catch (SQLException e) {
            return null;
        }
    }

    private static String toSnake(String name) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < name.length(); i++) {
            char c = name.charAt(i);
            if (Character.isUpperCase(c)) {
                if (i > 0) {
                    sb.append('_');
                }
                sb.append(Character.toLowerCase(c));
            } else {
                sb.append(c);
            }
        }
        return sb.toString().toLowerCase(Locale.ROOT);
    }

    @Override
    public void stop() {
        running = false;
    }

    @Override
    public boolean isRunning() {
        return running;
    }

    private record ColumnInfo(boolean nullable, String defaultValue, int length) {
    }
}
