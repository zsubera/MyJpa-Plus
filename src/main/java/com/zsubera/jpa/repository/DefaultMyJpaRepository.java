package com.zsubera.jpa.repository;

import com.zsubera.jpa.softdelete.SoftDeleteBulkExecutor;
import com.zsubera.jpa.softdelete.SoftDeleteHelper;
import com.zsubera.jpa.update.AuditUtils;
import com.zsubera.jpa.util.CacheEvictionHelper;
import com.zsubera.jpa.util.EntityClassResolver;
import com.zsubera.jpa.util.InClauseBuilder;
import jakarta.persistence.EntityManager;
import java.util.List;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.data.jpa.domain.Specification;
import org.springframework.data.jpa.repository.support.JpaEntityInformation;
import org.springframework.data.jpa.repository.support.SimpleJpaRepository;
import org.springframework.data.repository.NoRepositoryBean;
import org.springframework.lang.Nullable;

/**
 * {@link MyJpaRepository} 接口的默认实现。配合 Spring Data 的自动仓储扫描自动注册为仓库基类。
 *
 * <p>
 * 当实体有 {@link com.zsubera.jpa.annotation.SoftDelete @SoftDelete} 字段时，查询会自动追加过滤条件。 使用
 * {@link com.zsubera.jpa.annotation.IgnoreSoftDelete @IgnoreSoftDelete} 注解可跳过自动过滤。
 *
 * <p>
 * <strong>自动注册：</strong>引入 myjpa-plus 依赖后，此基类通过
 * {@link com.zsubera.jpa.autoconfigure.MyJpaPlusAutoConfiguration} 自动注册，
 * 无需在 {@code @EnableJpaRepositories} 中手动指定 {@code repositoryBaseClass}。
 *
 * <p>
 * 如需自定义基类，可通过 {@code @EnableJpaRepositories(repositoryBaseClass = ...)} 覆盖。
 *
 * @param <T> 实体类型
 * @param <ID> ID 类型
 * @see com.zsubera.jpa.annotation.SoftDelete
 * @see com.zsubera.jpa.annotation.IgnoreSoftDelete
 * @see com.zsubera.jpa.repository.MyJpaRepositoryFactoryBean
 */
@NoRepositoryBean
public class DefaultMyJpaRepository<T, ID> extends SimpleJpaRepository<T, ID> implements MyJpaRepository<T, ID> {

    private static final Logger log = LoggerFactory.getLogger(DefaultMyJpaRepository.class);

    private final Class<T> domainClass;
    private final EntityManager entityManager;
    private final JpaEntityInformation<T, ?> entityInformation;
    private final @Nullable String softDeleteFieldName;

    /**
     * 全局配置提供者。通过 {@link #setGlobalConfigProvider(ConfigProvider)} 注入。
     */
    private static volatile ConfigProvider globalConfigProvider;

    /**
     * autoFilter 的 ThreadLocal 覆盖值。设置后（非 null）会覆盖全局配置，支持按请求控制软删除过滤行为。
     *
     * <p>
     * 与 Java 21+ 虚拟线程兼容：每个虚拟线程拥有独立的 ThreadLocal 映射，
     * 因此状态不会在虚拟线程之间泄漏。推荐使用 {@link #withAutoFilterOverride(Boolean, Runnable)}
     * 自动管理生命周期以确保异常安全。
     */
    private static final ThreadLocal<Boolean> AUTO_FILTER_OVERRIDE = new ThreadLocal<>();

    /**
     * 配置提供者接口，用于替代静态可变状态。
     */
    public interface ConfigProvider {
        boolean isAutoFilterEnabled();

        boolean isBlockUnconditionalDelete();
    }

    /**
     * 创建可变的配置提供者实例。
     *
     * @param autoFilter 自动过滤开关初始值
     * @param blockDelete 阻断无条件删除开关初始值
     * @return 可变的配置提供者实例
     */
    public static ConfigProvider createMutableConfigProvider(boolean autoFilter, boolean blockDelete) {
        return new MutableConfigProvider(autoFilter, blockDelete);
    }

    /**
     * 可变的配置提供者实现，支持运行时更新配置值。
     */
    private static class MutableConfigProvider implements ConfigProvider {
        private volatile boolean autoFilter;
        private volatile boolean blockDelete;

        MutableConfigProvider(boolean autoFilter, boolean blockDelete) {
            this.autoFilter = autoFilter;
            this.blockDelete = blockDelete;
        }

        @Override
        public boolean isAutoFilterEnabled() {
            return autoFilter;
        }

        @Override
        public boolean isBlockUnconditionalDelete() {
            return blockDelete;
        }

        void setAutoFilterEnabled(boolean enabled) {
            this.autoFilter = enabled;
        }

        void setBlockUnconditionalDelete(boolean blocked) {
            this.blockDelete = blocked;
        }
    }

    /**
     * 设置全局配置提供者。由自动配置类在启动时调用。
     *
     * @param provider 配置提供者
     */
    public static void setGlobalConfigProvider(ConfigProvider provider) {
        globalConfigProvider = provider;
    }

    private static <R> R resolveGlobalConfig(
        java.util.function.Function<com.zsubera.jpa.autoconfigure.MyJpaPlusGlobalConfig, R> globalGetter,
        java.util.function.Function<ConfigProvider, R> providerGetter, R defaultValue) {
        com.zsubera.jpa.autoconfigure.MyJpaPlusGlobalConfig config =
            com.zsubera.jpa.autoconfigure.GlobalConfigHolder.getConfig();
        if (config != null) {
            return globalGetter.apply(config);
        }
        ConfigProvider provider = globalConfigProvider;
        if (provider != null) {
            return providerGetter.apply(provider);
        }
        return defaultValue;
    }

    /**
     * 获取当前全局自动过滤开关状态。
     *
     * @return 如果自动过滤已启用返回 true
     */
    public static boolean isAutoFilterEnabled() {
        return resolveGlobalConfig(com.zsubera.jpa.autoconfigure.MyJpaPlusGlobalConfig::isSoftDeleteAutoFilter,
            ConfigProvider::isAutoFilterEnabled, true);
    }

    /**
     * 获取当前无条件硬删除阻断开关状态。
     *
     * @return 如果阻断已启用返回 true
     */
    public static boolean isBlockUnconditionalDelete() {
        return resolveGlobalConfig(com.zsubera.jpa.autoconfigure.MyJpaPlusGlobalConfig::isBlockUnconditionalDelete,
            ConfigProvider::isBlockUnconditionalDelete, true);
    }

    /**
     * 检查是否应该阻断无条件硬删除操作。
     *
     * <p>
     * 同时满足以下条件时返回 true：
     * <ul>
     * <li>{@code blockUnconditionalDelete} 全局开关为 true</li>
     * <li>当前实体拥有 {@code @SoftDelete} 字段</li>
     * </ul>
     *
     * @return 如果应该阻断返回 true
     */
    private boolean shouldBlockHardDelete() {
        return isBlockUnconditionalDelete() && softDeleteFieldName != null;
    }

    /**
     * 使用 AUTO_FILTER_OVERRIDE 执行操作，自动在 finally 块中清理。防止异常发生时 ThreadLocal 泄漏。
     *
     * <p>
     * 与 Java 21+ 虚拟线程兼容。每个虚拟线程拥有独立的 ThreadLocal 映射，
     * 因此覆盖状态不会泄漏到其他虚拟线程或平台线程。
     *
     * @param value 覆盖值（null 表示清除）
     * @param action 要执行的操作
     */
    public static void withAutoFilterOverride(Boolean value, Runnable action) {
        runWithOverride(value, () -> {
            action.run();
            return null;
        });
    }

    /**
     * 使用 AUTO_FILTER_OVERRIDE 执行 Supplier，自动在 finally 块中清理。防止异常发生时 ThreadLocal 泄漏。
     *
     * @param value 覆盖值（null 表示清除）
     * @param supplier 要执行的 Supplier
     * @param <R> 返回类型
     * @return Supplier 的返回结果
     */
    public static <R> R withAutoFilterOverride(Boolean value, java.util.function.Supplier<R> supplier) {
        return runWithOverride(value, supplier);
    }

    private static <R> R runWithOverride(Boolean value, java.util.function.Supplier<R> supplier) {
        Boolean previous = AUTO_FILTER_OVERRIDE.get();
        if (value == null) {
            AUTO_FILTER_OVERRIDE.remove();
        } else {
            AUTO_FILTER_OVERRIDE.set(value);
        }
        try {
            return supplier.get();
        } finally {
            if (previous != null) {
                AUTO_FILTER_OVERRIDE.set(previous);
            } else {
                AUTO_FILTER_OVERRIDE.remove();
            }
        }
    }

    /**
     * 清除当前线程的 AUTO_FILTER_OVERRIDE ThreadLocal 值。 在应用关闭或 ServletContext 销毁时调用以防止 ThreadLocal 泄漏。
     *
     * <p>
     * 注意：在虚拟线程环境下，每个虚拟线程的 ThreadLocal 是独立的，
     * 因此此方法仅清除当前虚拟线程/平台线程的状态。
     */
    public static void clearThreadLocal() {
        AUTO_FILTER_OVERRIDE.remove();
    }

    /**
     * 获取当前线程的 AUTO_FILTER_OVERRIDE 值，供 MyJpaTemplate 等外部组件使用。
     *
     * @return 当前覆盖值（null 表示未设置）
     */
    public static Boolean getAutoFilterOverride() {
        return AUTO_FILTER_OVERRIDE.get();
    }

    /**
     * 在异步边界前捕获并重置 AUTO_FILTER_OVERRIDE 状态，返回原始覆盖值用于后续恢复。
     *
     * <p>
     * 此方法用于 {@code @Async}、{@code CompletableFuture}、响应式流等异步机制。
     * 在异步任务提交前调用此方法捕获状态，然后在异步任务中调用
     * {@link #restoreForAsync(Boolean)} 恢复状态。
     *
     * <p>
     * 配合 {@link #createTaskDecorator()} 可自动管理异步任务的生命周期：
     *
     * <pre>{@code
     * @Bean
     * public TaskDecorator myTaskDecorator() {
     *     return DefaultMyJpaRepository.createTaskDecorator();
     * }
     * }</pre>
     *
     * @return 当前线程的 AUTO_FILTER_OVERRIDE 值（null 表示未设置）
     */
    public static Boolean captureAndResetForAsync() {
        Boolean value = AUTO_FILTER_OVERRIDE.get();
        if (value != null) {
            AUTO_FILTER_OVERRIDE.remove();
        }
        return value;
    }

    /**
     * 在异步任务中恢复之前捕获的 AUTO_FILTER_OVERRIDE 状态。
     *
     * <p>
     * 配合 {@link #captureAndResetForAsync()} 使用，确保异步任务继承父线程的覆盖状态。
     *
     * @param capturedValue 之前通过 {@link #captureAndResetForAsync()} 捕获的覆盖值
     */
    public static void restoreForAsync(Boolean capturedValue) {
        if (capturedValue != null) {
            AUTO_FILTER_OVERRIDE.set(capturedValue);
        }
    }

    /**
     * 创建 {@link org.springframework.core.task.TaskDecorator}，自动在异步任务前后
     * 捕获和恢复 AUTO_FILTER_OVERRIDE 状态。
     *
     * <p>
     * 使用方式：
     * <pre>{@code
     * @Bean
     * public AsyncTaskExecutor asyncTaskExecutor() {
     *     ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
     *     executor.setTaskDecorator(DefaultMyJpaRepository.createTaskDecorator());
     *     return executor;
     * }
     * }</pre>
     *
     * @return TaskDecorator 实例
     */
    public static org.springframework.core.task.TaskDecorator createTaskDecorator() {
        return runnable -> {
            Boolean captured = captureAndResetForAsync();
            int ignoreCount = SoftDeleteContext.captureAndResetForAsync();
            try {
                return () -> {
                    try {
                        restoreForAsync(captured);
                        SoftDeleteContext.restoreForAsync(ignoreCount);
                        runnable.run();
                    } finally {
                        AUTO_FILTER_OVERRIDE.remove();
                        SoftDeleteContext.reset();
                    }
                };
            } catch (RuntimeException e) {
                // Restore parent's ThreadLocal so the decorator's own state isn't lost
                restoreForAsync(captured);
                SoftDeleteContext.restoreForAsync(ignoreCount);
                throw e;
            }
        };
    }

    /**
     * ponytail: 在事务完成后自动清理 AUTO_FILTER_OVERRIDE ThreadLocal，防止泄漏。
     * 当使用 withAutoFilterOverride() 时，try/finally 已保证清理。
     * 此方法作为安全网，处理直接设置 ThreadLocal 但忘记清理的场景。
     *
     * <p>
     * 注意：仅清理注册时已存在的 ThreadLocal 状态。如果外层作用域在事务期间
     * 设置了新的 ThreadLocal 值，清理不会覆盖外层作用域的状态。
     */
    public static void registerTransactionCleanup() {
        if (org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive()) {
            // 捕获注册时的 ThreadLocal 快照，仅清理本次事务设置的状态
            Boolean overrideSnapshot = AUTO_FILTER_OVERRIDE.get();
            org.springframework.transaction.support.TransactionSynchronizationManager
                .registerSynchronization(new org.springframework.transaction.support.TransactionSynchronization() {
                    @Override
                    public void afterCompletion(int status) {
                        // 仅在 ThreadLocal 未被外层作用域修改时清理
                        if (java.util.Objects.equals(AUTO_FILTER_OVERRIDE.get(), overrideSnapshot)) {
                            AUTO_FILTER_OVERRIDE.remove();
                        }
                        // SoftDeleteContext 由 pushIgnore/popIgnore 的 try/finally 管理，
                        // 此处不重置以避免破坏外层作用域的 IGNORE_COUNT
                    }
                });
        }
    }

    /**
     * 便捷构造器：只需实体类与 EntityManager，内部自行构建 {@link JpaEntityInformation}。
     *
     * <p>自定义仓储基类（{@code <接口名>Impl extends DefaultMyJpaRepository}）可直接写：</p>
     *
     * <pre>{@code
     * public class SysUserRepositoryImpl extends DefaultMyJpaRepository<SysUser, Long>
     *         implements SysUserRepository {
     *     public SysUserRepositoryImpl(EntityManager em) {
     *         super(SysUser.class, em);
     *     }
     * }
     * }</pre>
     *
     * @param entityClass   实体类
     * @param entityManager EntityManager
     */
    public DefaultMyJpaRepository(Class<T> entityClass, EntityManager entityManager) {
        this(org.springframework.data.jpa.repository.support.JpaEntityInformationSupport
            .getEntityInformation(entityClass, entityManager), entityManager);
    }

    public DefaultMyJpaRepository(JpaEntityInformation<T, ?> entityInformation, EntityManager entityManager) {
        super(entityInformation, entityManager);
        this.domainClass = entityInformation.getJavaType();
        this.entityManager = entityManager;
        this.entityInformation = entityInformation;
        this.softDeleteFieldName = SoftDeleteHelper.findSoftDeleteField(domainClass);
    }

    /**
     * 检查当前调用是否应该应用软删除过滤。
     *
     * <p>
     * 使用 {@link SoftDeleteContext} 的 ThreadLocal 标志判断， 由 {@link IgnoreSoftDeleteAdvisor} 在方法调用前自动设置。替代了原先基于栈遍历的检测方案。
     *
     * <p>
     * 同时检查全局 {@code auto-filter} 配置，与 {@link com.zsubera.jpa.autoconfigure.SoftDeleteFilterBean} 保持一致。 当
     * {@code auto-filter=false} 时，Repository 层面也停止自动过滤。
     *
     * @return 如果应该应用过滤返回 true
     */
    private boolean shouldApplySoftDeleteFilter() {
        Boolean override = AUTO_FILTER_OVERRIDE.get();
        boolean effectiveAutoFilter = (override != null) ? override : isAutoFilterEnabled();
        return effectiveAutoFilter && softDeleteFieldName != null && !SoftDeleteContext.isIgnoreSoftDelete();
    }

    private Specification<T> mergeSoftDeleteFilter(@Nullable Specification<T> spec) {
        if (!shouldApplySoftDeleteFilter()) {
            return spec == null ? (root, query, cb) -> cb.conjunction() : spec;
        }
        Specification<T> softDeleteSpec = SoftDeleteHelper.isNotDeleted(domainClass);
        if (softDeleteSpec == null) {
            log.debug("No soft delete field found for {}, skipping filter", domainClass.getSimpleName());
            return spec == null ? (root, query, cb) -> cb.conjunction() : spec;
        }
        return spec == null ? softDeleteSpec : spec.and(softDeleteSpec);
    }

    // ---- 覆盖查询方法，自动注入软删除条件 ----

    @Override
    public List<T> findAll() {
        return super.findAll(mergeSoftDeleteFilter(null));
    }

    @Override
    public List<T> findAll(Sort sort) {
        return super.findAll(mergeSoftDeleteFilter(null), sort);
    }

    @Override
    public Page<T> findAll(Pageable pageable) {
        return super.findAll(mergeSoftDeleteFilter(null), pageable);
    }

    @Override
    public List<T> findAll(Specification<T> spec) {
        if (spec instanceof com.zsubera.jpa.spec.QuerySpec sp && sp.isProjectionMode()) {
            throw new UnsupportedOperationException("findAll(Specification) does not support projection mode. "
                + "Use find(Class<R>, Specification) instead, e.g.: find(Tuple.class, spec)");
        }
        return super.findAll(mergeSoftDeleteFilter(spec));
    }

    /**
     * 覆写 QuerySpec 重载，避免 Spring Data 的 {@code DefaultMethodInvokingMethodInterceptor}
     * 通过 {@code MethodHandles.findSpecial()}（非虚分派）调用接口默认方法时绕过 CGLIB 代理。
     *
     * <p>此覆盖确保代理类的方法表中有此方法的覆盖，使 {@code MethodHandle.invoke()}
     * 通过虚分派正确路由到基类实现。
     */
    public List<T> findAll(com.zsubera.jpa.spec.QuerySpec<T> qs) {
        return findAll((Specification<T>)qs);
    }

    @Override
    public Page<T> findAll(Specification<T> spec, Pageable pageable) {
        if (spec instanceof com.zsubera.jpa.spec.QuerySpec sp && sp.isProjectionMode()) {
            throw new UnsupportedOperationException(
                "findAll(Specification, Pageable) does not support projection mode. "
                    + "Use find(Class<R>, Specification) instead, e.g.: find(Tuple.class, spec)");
        }
        return super.findAll(mergeSoftDeleteFilter(spec), pageable);
    }

    @Override
    public List<T> findAll(Specification<T> spec, Sort sort) {
        if (spec instanceof com.zsubera.jpa.spec.QuerySpec sp && sp.isProjectionMode()) {
            throw new UnsupportedOperationException("findAll(Specification, Sort) does not support projection mode. "
                + "Use find(Class<R>, Specification) instead, e.g.: find(Tuple.class, spec)");
        }
        return super.findAll(mergeSoftDeleteFilter(spec), sort);
    }

    @Override
    public Optional<T> findOne(Specification<T> spec) {
        if (spec instanceof com.zsubera.jpa.spec.QuerySpec sp && sp.isProjectionMode()) {
            throw new UnsupportedOperationException("findOne(Specification) does not support projection mode. "
                + "Use find(Class<R>, Specification) instead, e.g.: find(Tuple.class, spec)");
        }
        return super.findOne(mergeSoftDeleteFilter(spec));
    }

    @Override
    public long count() {
        return super.count(mergeSoftDeleteFilter(null));
    }

    @Override
    public long count(Specification<T> spec) {
        return super.count(mergeSoftDeleteFilter(spec));
    }

    @Override
    public boolean exists(Specification<T> spec) {
        return super.exists(mergeSoftDeleteFilter(spec));
    }

    @Override
    public <R> List<R> find(Class<R> resultType,
        java.util.function.Consumer<com.zsubera.jpa.spec.QuerySpec<T>> config) {
        com.zsubera.jpa.spec.QuerySpec<T> querySpec = com.zsubera.jpa.spec.QuerySpec.of(config);
        if (resultType == domainClass) {
            @SuppressWarnings("unchecked")
            List<R> result = (List<R>)super.findAll(mergeSoftDeleteFilter(querySpec));
            return result;
        }
        if (querySpec.isProjectionMode()) {
            return executeTypedProjection(querySpec, resultType);
        }
        throw new IllegalArgumentException("Projection query requires a QuerySpec with select(). "
            + "Use QuerySpec.select() to configure projection fields, e.g.: "
            + "find(NameDto.class, new QuerySpec<T>().select(...).eq(...))");
    }

    // ---- 投影查询分支 ----

    @SuppressWarnings({"unchecked", "rawtypes"})
    private <R> List<R> executeTypedProjection(com.zsubera.jpa.spec.QuerySpec<T> sp, Class<R> resultType) {
        Specification<T> softDeleteSpec =
            shouldApplySoftDeleteFilter() ? SoftDeleteHelper.isNotDeleted(domainClass) : null;
        com.zsubera.jpa.spec.QueryProjectionSupport qps = new com.zsubera.jpa.spec.QueryProjectionSupport(domainClass,
            sp, softDeleteSpec, sp.getProjectionFieldsWithAlias());
        int maxResults = com.zsubera.jpa.autoconfigure.GlobalConfigHolder.resolveConfigValue(
            com.zsubera.jpa.autoconfigure.MyJpaPlusGlobalConfig::getMaxResults,
            com.zsubera.jpa.template.MyJpaTemplate.DEFAULT_MAX_RESULTS);
        if (resultType == jakarta.persistence.Tuple.class) {
            return (List)qps.toTupleList(entityManager, maxResults);
        }
        return (List)qps.toDtoList(entityManager, resultType, maxResults);
    }

    /**
     * 覆盖 findById() 以支持软删除过滤。
     *
     * <p>
     * 默认的 {@link SimpleJpaRepository#findById(Object)} 不会过滤软删除记录， 导致用户可能通过 {@code repository.findById(id)} 获取已删除的实体。
     * 此实现会自动追加软删除过滤条件，确保已删除的实体返回 {@link Optional#empty()}。
     *
     * <p>
     * 对于软删除实体，直接使用 Specification 查询以避免将已删除实体加载到持久化上下文中（防止 PC 污染）。
     *
     * @param id 实体 ID，不能为 {@code null}
     * @return 包含实体的 {@link Optional}，如果实体不存在或已软删除则返回 {@link Optional#empty()}
     */
    /**
     * 构建按单个 ID 匹配并合并软删除过滤器的 Specification。
     *
     * @param id 实体 ID
     * @return 合并后的 Specification
     */
    /**
     * 覆写 getReferenceById() 以支持软删除过滤。
     *
     * <p>
     * 默认的 {@link SimpleJpaRepository#getReferenceById(Object)} 直接返回 JPA 代理，
     * 绕过软删除过滤。调用者可能在已删除实体上执行操作（如级联关联），导致数据不一致。
     *
     * <p>
     * 此实现先尝试 {@link #findById(ID)} 进行软删除过滤，找到实体后通过
     * {@link EntityManager#getReference(Class, Object)} 返回代理。
     * 如果实体不存在或已软删除，抛出 {@link jakarta.persistence.EntityNotFoundException}。
     *
     * @param id 实体 ID，不能为 {@code null}
     * @return 实体的 JPA 代理引用
     * @throws jakarta.persistence.EntityNotFoundException 如果实体不存在或已软删除
     */
    @Override
    public T getReferenceById(ID id) {
        if (id == null) {
            throw new IllegalArgumentException("ID must not be null");
        }
        // ponytail: 使用 count 查询验证存在性，避免将整个实体加载到 PC 中。
        // count 仅传输一行计数，不加载实体数据，保留 getReference 返回代理的轻量语义。
        if (shouldApplySoftDeleteFilter()) {
            if (!exists(withIdAndSoftDelete(id))) {
                throw new jakarta.persistence.EntityNotFoundException(
                    "Entity " + domainClass.getSimpleName() + " with id " + id + " not found or soft-deleted");
            }
        } else if (!super.existsById(id)) {
            throw new jakarta.persistence.EntityNotFoundException(
                "Entity " + domainClass.getSimpleName() + " with id " + id + " not found");
        }
        return entityManager.getReference(domainClass, id);
    }

    private Specification<T> withIdAndSoftDelete(ID id) {
        String idFieldName = EntityClassResolver.resolveIdFieldName(domainClass);
        Specification<T> idSpec = Specification.where((root, query, cb) -> cb.equal(root.get(idFieldName), id));
        Specification<T> softDeleteSpec = SoftDeleteHelper.isNotDeleted(domainClass);
        return softDeleteSpec != null ? idSpec.and(softDeleteSpec) : idSpec;
    }

    @Override
    public Optional<T> findById(ID id) {
        if (id == null) {
            return Optional.empty();
        }
        if (!shouldApplySoftDeleteFilter()) {
            // ponytail: 无软删除过滤时使用 entityManager.find()，返回 managed 实体。
            // 有软删除过滤时使用 Specification 查询，返回 detached 实体。
            // 两种路径的实体生命周期状态不同，调用方应注意一致性。
            return Optional.ofNullable(entityManager.find(domainClass, id));
        }
        // 复合主键（@IdClass / @EmbeddedId）无法用单字段 Specification 比较，
        // 回退到 entityManager.find() + 手动软删除检查。
        if (com.zsubera.jpa.util.EntityClassResolver.hasCompositeKey(domainClass)) {
            T entity = entityManager.find(domainClass, id);
            if (entity == null) {
                return Optional.empty();
            }
            if (isSoftDeleted(entity)) {
                // ponytail: Detach the soft-deleted entity to prevent persistence context pollution.
                // Without detach, the managed entity remains in PC and could interfere with
                // other operations in the same transaction (e.g., JPQL queries without soft-delete filter).
                entityManager.detach(entity);
                return Optional.empty();
            }
            return Optional.of(entity);
        }
        return findOne(withIdAndSoftDelete(id));
    }

    @Override
    public boolean existsById(ID id) {
        if (id == null) {
            return false;
        }
        if (!shouldApplySoftDeleteFilter()) {
            return super.existsById(id);
        }
        if (com.zsubera.jpa.util.EntityClassResolver.hasCompositeKey(domainClass)) {
            T entity = entityManager.find(domainClass, id);
            if (entity == null) {
                return false;
            }
            if (isSoftDeleted(entity)) {
                entityManager.detach(entity);
                return false;
            }
            return true;
        }
        return exists(withIdAndSoftDelete(id));
    }

    /**
     * 覆写 findAllById() 以支持软删除过滤。
     *
     * <p>
     * 默认的 {@link SimpleJpaRepository#findAllById(Iterable)} 不会过滤软删除记录。 此实现会自动追加软删除过滤条件，确保已删除的实体不被返回。
     *
     * @param ids 实体 ID 集合
     * @return 未被软删除的实体列表
     */
    @Override
    public List<T> findAllById(Iterable<ID> ids) {
        if (ids == null) {
            throw new IllegalArgumentException("ids must not be null");
        }
        if (!shouldApplySoftDeleteFilter()) {
            return super.findAllById(ids);
        }
        java.util.List<ID> idList = new java.util.ArrayList<>();
        ids.forEach(idList::add);
        if (idList.isEmpty()) {
            return java.util.Collections.emptyList();
        }
        // 复合主键无法用单字段 Specification 的 IN 子句比较，
        // 回退到默认查询 + 手动过滤软删除记录。
        if (com.zsubera.jpa.util.EntityClassResolver.hasCompositeKey(domainClass)) {
            List<T> all = super.findAllById(idList);
            if (softDeleteFieldName == null) {
                return all;
            }
            return all.stream().filter(e -> !isSoftDeleted(e)).toList();
        }
        String idFieldName = EntityClassResolver.resolveIdFieldName(domainClass);
        Specification<T> idSpec = Specification
            .where((root, query, cb) -> com.zsubera.jpa.util.InClauseBuilder.in(cb, root.get(idFieldName), idList));
        Specification<T> softDeleteSpec = SoftDeleteHelper.isNotDeleted(domainClass);
        if (softDeleteSpec == null) {
            return super.findAll(idSpec);
        }
        return super.findAll(idSpec.and(softDeleteSpec));
    }

    /**
     * 检查实体是否已被软删除。
     *
     * @param entity 要检查的实体
     * @return 如果实体已被软删除返回 true
     */
    @SuppressWarnings("unchecked")
    private boolean isSoftDeleted(T entity) {
        if (softDeleteFieldName == null) {
            return false;
        }
        java.lang.reflect.Field field =
            com.zsubera.jpa.softdelete.SoftDeleteHelper.getField(domainClass, softDeleteFieldName);
        if (field == null) {
            return false;
        }
        try {
            field.setAccessible(true);
            Object value = field.get(entity);
            com.zsubera.jpa.annotation.SoftDelete annotation =
                field.getAnnotation(com.zsubera.jpa.annotation.SoftDelete.class);
            com.zsubera.jpa.softdelete.SoftDeleteHelper.ResolvedDeletedValue resolved =
                com.zsubera.jpa.softdelete.SoftDeleteHelper.resolveDeletedValue(domainClass, field, annotation);
            if (resolved.booleanField()) {
                return Boolean.TRUE.equals(value);
            }
            return java.util.Objects.equals(value, resolved.dbValue());
        } catch (IllegalAccessException e) {
            log.warn("Failed to check soft-delete status for {}: {}", domainClass.getSimpleName(), e.getMessage());
            return false;
        }
    }

    /**
     * 静默版本的按 ID 删除。实体不存在或已软删除时不抛异常。
     *
     * @param id 实体 ID，不能为 {@code null}
     * @return 如果成功删除返回 true，如果实体不存在或已软删除返回 false
     */
    public boolean deleteByIdIfExists(ID id) {
        if (id == null) {
            throw new IllegalArgumentException("ID must not be null");
        }
        if (shouldApplySoftDeleteFilter()) {
            @SuppressWarnings("unchecked")
            ID castId = id;
            int updated = SoftDeleteBulkExecutor.softDeleteByIds(entityManager, domainClass, java.util.List.of(castId));
            return updated > 0;
        }
        if (shouldBlockHardDelete()) {
            throw new IllegalStateException("Hard DELETE on " + domainClass.getSimpleName()
                + " is blocked because the entity has a @SoftDelete field. "
                + "Set DefaultMyJpaRepository.setBlockUnconditionalDelete(false) to allow this operation.");
        }
        String idFieldName = EntityClassResolver.resolveIdFieldName(domainClass);
        jakarta.persistence.criteria.CriteriaBuilder cb = entityManager.getCriteriaBuilder();
        jakarta.persistence.criteria.CriteriaDelete<T> delete = cb.createCriteriaDelete(domainClass);
        jakarta.persistence.criteria.Root<T> root = delete.from(domainClass);
        delete.where(cb.equal(root.get(idFieldName), id));
        int deleted = entityManager.createQuery(delete).executeUpdate();
        if (deleted > 0) {
            com.zsubera.jpa.util.CacheEvictionHelper.evictEntityCache(entityManager, domainClass);
            com.zsubera.jpa.softdelete.SoftDeleteBulkExecutor.publishEvent(domainClass, deleted);
        }
        return deleted > 0;
    }

    /**
     * 执行删除操作的统一入口：软删除 → 硬删除阻断 → 硬删除回退。
     *
     * <p>
     * 三路分支逻辑：
     * <ol>
     * <li>软删除过滤启用 → 执行 {@code softAction}（如批量 UPDATE deleted=true）</li>
     * <li>实体有 @SoftDelete 且阻断开关启用 → 抛出 IllegalStateException</li>
     * <li>其他情况 → 执行 {@code hardAction}（如标准 DELETE）</li>
     * </ol>
     *
     * @param softAction 软删除操作（在 shouldApplySoftDeleteFilter() 为 true 时执行）
     * @param hardAction 硬删除回退操作（在不满足软删除和阻断条件时执行）
     */
    private void executeDeleteOrBlock(Runnable softAction, Runnable hardAction) {
        if (shouldApplySoftDeleteFilter()) {
            softAction.run();
        } else if (shouldBlockHardDelete()) {
            throw new IllegalStateException("Unconditional hard DELETE on " + domainClass.getSimpleName()
                + " is blocked because the entity has a @SoftDelete field. "
                + "Set DefaultMyJpaRepository.setBlockUnconditionalDelete(false) to allow this operation.");
        } else {
            if (softDeleteFieldName != null && log.isWarnEnabled()) {
                log.warn("AUDIT: Executing unconditional hard DELETE on {} with @SoftDelete field "
                    + "(autoFilter=false). Call stack: {}", domainClass.getSimpleName(), AuditUtils.getCallStack());
            }
            hardAction.run();
        }
    }

    /**
     * 覆写 deleteAll() 以支持软删除。使用批量 UPDATE 替代逐条操作以避免 N+1 查询。
     *
     * <p>
     * 当软删除过滤启用时，使用 SoftDeleteHelper.softDeleteAll() 批量更新。 当软删除过滤禁用时，执行标准的硬删除。
     */
    @Override
    public void deleteAll() {
        executeDeleteOrBlock(() -> {
            if (log.isWarnEnabled()) {
                log.warn("AUDIT: Executing soft DELETE ALL on {} (autoFilter enabled). Call stack: {}",
                    domainClass.getSimpleName(), AuditUtils.getCallStack());
            }
            SoftDeleteBulkExecutor.softDeleteAll(entityManager, domainClass, true);
        }, () -> {
            jakarta.persistence.criteria.CriteriaBuilder cb = entityManager.getCriteriaBuilder();
            jakarta.persistence.criteria.CriteriaDelete<T> delete = cb.createCriteriaDelete(domainClass);
            delete.from(domainClass);
            int affected = entityManager.createQuery(delete).executeUpdate();
            com.zsubera.jpa.util.CacheEvictionHelper.evictEntityCache(entityManager, domainClass);
            com.zsubera.jpa.softdelete.SoftDeleteBulkExecutor.publishEvent(domainClass, affected);
        });
    }

    /**
     * 覆写 deleteAllById() 以支持软删除。使用批量 UPDATE 替代逐条操作以避免 N+1 查询。
     *
     * @param ids 要删除的实体 ID 集合
     */
    @Override
    public void deleteAllById(Iterable<? extends ID> ids) {
        if (ids == null) {
            throw new IllegalArgumentException("ids must not be null");
        }
        java.util.List<ID> idList = new java.util.ArrayList<>();
        ids.forEach(idList::add);
        if (idList.isEmpty()) {
            return;
        }
        executeDeleteOrBlock(() -> SoftDeleteBulkExecutor.softDeleteByIds(entityManager, domainClass, idList), () -> {
            // 硬删除路径使用 CriteriaDelete 批量操作，避免 super.deleteAllById()
            // 内部回调 this.deleteById() 导致 N 次独立 findById + remove 查询。
            // 按 InClauseBuilder 的 maxInClauseSize 分批执行，避免超出数据库 IN 子句参数限制。
            String idFieldName = EntityClassResolver.resolveIdFieldName(domainClass);
            int batchSize = InClauseBuilder.getMaxInClauseSize();
            int totalAffected = 0;
            for (int i = 0; i < idList.size(); i += batchSize) {
                List<ID> batch = idList.subList(i, Math.min(i + batchSize, idList.size()));
                jakarta.persistence.criteria.CriteriaBuilder cb = entityManager.getCriteriaBuilder();
                jakarta.persistence.criteria.CriteriaDelete<T> delete = cb.createCriteriaDelete(domainClass);
                jakarta.persistence.criteria.Root<T> root = delete.from(domainClass);
                delete.where(root.get(idFieldName).in(batch));
                totalAffected += entityManager.createQuery(delete).executeUpdate();
            }
            CacheEvictionHelper.evictEntityCache(entityManager, domainClass);
            com.zsubera.jpa.softdelete.SoftDeleteBulkExecutor.publishEvent(domainClass, totalAffected);
        });
    }

    /**
     * 覆写 deleteInBatch() 以支持软删除。使用 SoftDeleteHelper 批量软删除。
     *
     * @param entities 要删除的实体集合
     */
    @Override
    public void deleteInBatch(Iterable<T> entities) {
        if (entities == null) {
            throw new IllegalArgumentException("entities must not be null");
        }
        // 在分派到软删除/硬删除路径之前验证 null 实体，确保两条路径都受益
        java.util.List<T> validatedEntities = new java.util.ArrayList<>();
        int index = 0;
        for (T entity : entities) {
            if (entity == null) {
                throw new IllegalArgumentException("entities[" + index + "] must not be null");
            }
            index++;
            validatedEntities.add(entity);
        }
        executeDeleteOrBlock(() -> {
            java.util.List<ID> idList = new java.util.ArrayList<>();
            java.util.List<T> skippedEntities = new java.util.ArrayList<>();
            jakarta.persistence.PersistenceUnitUtil util =
                entityManager.getEntityManagerFactory().getPersistenceUnitUtil();
            for (T entity : validatedEntities) {
                @SuppressWarnings("unchecked")
                ID id = (ID)util.getIdentifier(entity);
                if (id != null) {
                    idList.add(id);
                } else {
                    skippedEntities.add(entity);
                }
            }
            if (!skippedEntities.isEmpty()) {
                throw new IllegalArgumentException("deleteInBatch: Cannot delete " + skippedEntities.size()
                    + " entity(ies) because their IDs could not be extracted. "
                    + "This typically happens with detached entities or uninitialized proxies. "
                    + "Load entities within a transaction before calling deleteInBatch().");
            }
            if (!idList.isEmpty()) {
                SoftDeleteBulkExecutor.softDeleteByIds(entityManager, domainClass, idList);
            }
        }, () -> {
            // 硬删除路径使用 CriteriaDelete 批量操作，避免 super.deleteInBatch()
            // 内部回调 this.delete(T entity) 导致无限递归。
            java.util.List<ID> idList = new java.util.ArrayList<>();
            java.util.List<T> skippedEntities = new java.util.ArrayList<>();
            jakarta.persistence.PersistenceUnitUtil util =
                entityManager.getEntityManagerFactory().getPersistenceUnitUtil();
            for (T entity : validatedEntities) {
                @SuppressWarnings("unchecked")
                ID id = (ID)util.getIdentifier(entity);
                if (id != null) {
                    idList.add(id);
                } else {
                    skippedEntities.add(entity);
                }
            }
            if (!skippedEntities.isEmpty()) {
                throw new IllegalArgumentException("deleteInBatch: Cannot delete " + skippedEntities.size()
                    + " entity(ies) because their IDs could not be extracted. "
                    + "This typically happens with detached entities or uninitialized proxies. "
                    + "Load entities within a transaction before calling deleteInBatch().");
            }
            String idFieldName = EntityClassResolver.resolveIdFieldName(domainClass);
            int batchSize = InClauseBuilder.getMaxInClauseSize();
            int totalAffected = 0;
            for (int i = 0; i < idList.size(); i += batchSize) {
                List<ID> batch = idList.subList(i, Math.min(i + batchSize, idList.size()));
                jakarta.persistence.criteria.CriteriaBuilder cb = entityManager.getCriteriaBuilder();
                jakarta.persistence.criteria.CriteriaDelete<T> delete = cb.createCriteriaDelete(domainClass);
                jakarta.persistence.criteria.Root<T> root = delete.from(domainClass);
                delete.where(root.get(idFieldName).in(batch));
                totalAffected += entityManager.createQuery(delete).executeUpdate();
            }
            com.zsubera.jpa.util.CacheEvictionHelper.evictEntityCache(entityManager, domainClass);
            com.zsubera.jpa.softdelete.SoftDeleteBulkExecutor.publishEvent(domainClass, totalAffected);
        });
    }

    /**
     * 覆写 deleteAllInBatch() 以支持软删除。使用批量 UPDATE 替代逐条操作以避免 N+1 查询。
     */
    @Override
    public void deleteAllInBatch() {
        executeDeleteOrBlock(() -> {
            if (log.isWarnEnabled()) {
                log.warn("AUDIT: Executing soft DELETE ALL IN BATCH on {} (autoFilter enabled). Call stack: {}",
                    domainClass.getSimpleName(), AuditUtils.getCallStack());
            }
            SoftDeleteBulkExecutor.softDeleteAll(entityManager, domainClass, true);
        }, () -> {
            jakarta.persistence.criteria.CriteriaBuilder cb = entityManager.getCriteriaBuilder();
            jakarta.persistence.criteria.CriteriaDelete<T> delete = cb.createCriteriaDelete(domainClass);
            delete.from(domainClass);
            int affected = entityManager.createQuery(delete).executeUpdate();
            com.zsubera.jpa.util.CacheEvictionHelper.evictEntityCache(entityManager, domainClass);
            com.zsubera.jpa.softdelete.SoftDeleteBulkExecutor.publishEvent(domainClass, affected);
        });
    }

    /**
     * 覆写 deleteById(ID) 以支持软删除过滤。
     *
     * <p>
     * 默认的 {@link SimpleJpaRepository#deleteById(Object)} 直接调用 {@code entityManager.remove()}，
     * 绕过软删除逻辑。此实现通过 {@link #executeDeleteOrBlock} 统一处理软删除/硬删除/阻断三路分支。
     *
     * @param id 要删除的实体 ID
     */
    @Override
    public void deleteById(ID id) {
        if (id == null) {
            throw new IllegalArgumentException("ID must not be null");
        }
        executeDeleteOrBlock(
            () -> SoftDeleteBulkExecutor.softDeleteByIds(entityManager, domainClass, java.util.List.of(id)),
            () -> super.deleteById(id));
    }

    /**
     * 覆写 delete(T entity) 以支持软删除。
     *
     * <p>
     * 默认的 {@link SimpleJpaRepository#delete(Object)} 直接调用 {@code entityManager.remove()},
     * 绕过软删除逻辑和硬删除阻断。此实现提取实体 ID 后通过
     * {@link #executeDeleteOrBlock(Runnable, Runnable)} 统一处理三路分支。
     *
     * <p>
     * 注意：硬删除路径直接使用 {@link EntityManager#remove} 而非委托给
     * {@code super.deleteById()}，因为后者内部会回调 {@code this.delete(T entity)} 导致无限递归。
     *
     * @param entity 要删除的实体
     */
    @Override
    public void delete(T entity) {
        org.springframework.util.Assert.notNull(entity, "Entity must not be null");
        jakarta.persistence.PersistenceUnitUtil util = entityManager.getEntityManagerFactory().getPersistenceUnitUtil();
        @SuppressWarnings("unchecked")
        ID id = (ID)util.getIdentifier(entity);
        if (id == null) {
            throw new IllegalArgumentException("Cannot delete transient entity: " + entity.getClass().getSimpleName());
        }
        executeDeleteOrBlock(() -> {
            SoftDeleteBulkExecutor.softDeleteByIds(entityManager, domainClass, java.util.List.of(id));
            // Detach entity to prevent stale persistence context state from overwriting
            // the soft-delete on next em.flush(). Native SQL UPDATE bypasses JPA's
            // dirty-checking, so the in-memory entity retains old field values.
            entityManager.detach(entity);
        }, () -> {
            // 实体可能已游离（例如在无事务上下文中 findById 后传入），
            // 直接 entityManager.remove() 会抛 "Removing a detached instance"。
            // 这里先尝试按 id 取回受管实例，取不到再当作游离处理。
            T managed = entity;
            if (!entityManager.contains(entity)) {
                @SuppressWarnings("unchecked")
                Class<T> type = (Class<T>)domainClass;
                managed = entityManager.find(type, id);
            }
            if (managed == null) {
                // 库里已不存在：视为幂等删除
                return;
            }
            entityManager.remove(managed);
            com.zsubera.jpa.util.CacheEvictionHelper.evictL2CacheOnly(entityManager, domainClass);
            com.zsubera.jpa.softdelete.SoftDeleteBulkExecutor.publishEvent(domainClass, 1);
        });
    }

    /**
     * 覆写 deleteAll(Iterable) 以支持软删除。
     *
     * <p>
     * 默认实现逐条调用 {@code delete(T entity)} → {@code entityManager.remove()},
     * 绕过软删除逻辑。此实现提取所有实体 ID 后通过
     * {@link #executeDeleteOrBlock(Runnable, Runnable)} 统一处理三路分支。
     *
     * <p>
     * 注意：硬删除路径使用 CriteriaDelete 批量操作而非委托 {@code super.deleteAllById()},
     * 因为后者内部会回调 {@code this.delete(T entity)} 导致无限递归。
     *
     * @param entities 要删除的实体集合
     */
    @Override
    public void deleteAll(Iterable<? extends T> entities) {
        org.springframework.util.Assert.notNull(entities, "Entities must not be null");
        java.util.List<ID> ids = new java.util.ArrayList<>();
        java.util.List<T> skippedEntities = new java.util.ArrayList<>();
        jakarta.persistence.PersistenceUnitUtil util = entityManager.getEntityManagerFactory().getPersistenceUnitUtil();
        int index = 0;
        for (T entity : entities) {
            if (entity == null) {
                throw new IllegalArgumentException("entities[" + index + "] must not be null");
            }
            index++;
            @SuppressWarnings("unchecked")
            ID id = (ID)util.getIdentifier(entity);
            if (id != null) {
                ids.add(id);
            } else {
                skippedEntities.add(entity);
                log.warn(
                    "deleteAll: Could not extract ID from entity {}. "
                        + "Entity may be detached. Load the entity within a transaction before calling deleteAll().",
                    entity.getClass().getSimpleName());
            }
        }
        if (!skippedEntities.isEmpty()) {
            throw new IllegalArgumentException("deleteAll: Cannot delete " + skippedEntities.size()
                + " entity(ies) because their IDs could not be extracted. "
                + "This typically happens with detached entities or uninitialized proxies. "
                + "Load entities within a transaction before calling deleteAll().");
        }
        if (ids.isEmpty()) {
            return;
        }
        executeDeleteOrBlock(() -> SoftDeleteBulkExecutor.softDeleteByIds(entityManager, domainClass, ids), () -> {
            String idFieldName = EntityClassResolver.resolveIdFieldName(domainClass);
            int batchSize = InClauseBuilder.getMaxInClauseSize();
            int totalAffected = 0;
            for (int i = 0; i < ids.size(); i += batchSize) {
                List<ID> batch = ids.subList(i, Math.min(i + batchSize, ids.size()));
                jakarta.persistence.criteria.CriteriaBuilder cb = entityManager.getCriteriaBuilder();
                jakarta.persistence.criteria.CriteriaDelete<T> delete = cb.createCriteriaDelete(domainClass);
                jakarta.persistence.criteria.Root<T> root = delete.from(domainClass);
                delete.where(root.get(idFieldName).in(batch));
                totalAffected += entityManager.createQuery(delete).executeUpdate();
            }
            CacheEvictionHelper.evictEntityCache(entityManager, domainClass);
            com.zsubera.jpa.softdelete.SoftDeleteBulkExecutor.publishEvent(domainClass, totalAffected);
        });
    }

    // ---- 覆写 MyJpaRepository 默认的批量操作方法，使其尊重 AUTO_FILTER_OVERRIDE ----

    /**
     * 覆写接口默认的 update 方法，使其检查 AUTO_FILTER_OVERRIDE ThreadLocal。
     *
     * <p>
     * 接口默认方法仅检查全局配置，忽略了 ThreadLocal 覆盖值。
     * 此实现确保 {@link #withAutoFilterOverride(Boolean, Runnable)} 的行为一致。
     */
    @Override
    public int update(java.util.function.Consumer<com.zsubera.jpa.update.UpdateSpec<T>> config) {
        Class<T> entityClass = domainClass;
        com.zsubera.jpa.update.UpdateSpec<T> spec = new com.zsubera.jpa.update.UpdateSpec<>(entityClass);
        config.accept(spec);
        jakarta.persistence.EntityManager em = this.entityManager;
        // 软删除过滤由 UpdateSpec.buildPredicates() 自动注入，无需手动添加
        int affected = spec.executeInTransaction(em);
        if (affected > 0) {
            com.zsubera.jpa.softdelete.SoftDeleteBulkExecutor.publishEvent(entityClass, affected);
        }
        return affected;
    }

    /**
     * 覆写接口默认的 delete 方法，使其检查 AUTO_FILTER_OVERRIDE ThreadLocal。
     *
     * <p>
     * 接口默认方法仅检查全局配置，忽略了 ThreadLocal 覆盖值。
     * 此实现确保 {@link #withAutoFilterOverride(Boolean, Runnable)} 的行为一致。
     */
    @Override
    public int delete(java.util.function.Consumer<com.zsubera.jpa.update.DeleteSpec<T>> config) {
        Class<T> entityClass = domainClass;
        com.zsubera.jpa.update.DeleteSpec<T> spec = new com.zsubera.jpa.update.DeleteSpec<>(entityClass);
        config.accept(spec);
        jakarta.persistence.EntityManager em = this.entityManager;
        String sf = this.softDeleteFieldName;
        int affected;
        if (sf != null && shouldApplySoftDeleteFilter()) {
            java.lang.reflect.Field field = com.zsubera.jpa.softdelete.SoftDeleteHelper.getField(entityClass, sf);
            if (field == null) {
                throw new IllegalStateException("SoftDelete field '" + sf + "' not found on " + entityClass.getName()
                    + ". The field may have been removed or renamed.");
            }
            com.zsubera.jpa.annotation.SoftDelete annotation =
                field.getAnnotation(com.zsubera.jpa.annotation.SoftDelete.class);
            com.zsubera.jpa.softdelete.SoftDeleteHelper.ResolvedDeletedValue resolved =
                com.zsubera.jpa.softdelete.SoftDeleteHelper.resolveDeletedValue(entityClass, field, annotation);
            Object deletedVal = resolved.booleanField() ? Boolean.TRUE : resolved.dbValue();
            String tsField = annotation.deletedTimestampField();
            affected = spec.executeAsSoftDeleteInTransaction(em, sf, deletedVal,
                tsField != null && !tsField.isEmpty() ? tsField : null);
        } else if (sf != null && shouldBlockHardDelete()) {
            throw new IllegalStateException("Hard DELETE on " + entityClass.getSimpleName()
                + " is blocked because the entity has a @SoftDelete field. "
                + "Set myjpa-plus.soft-delete.auto-filter=false and "
                + "myjpa-plus.soft-delete.block-unconditional-delete=false to allow this operation.");
        } else {
            affected = spec.executeInTransaction(em);
        }
        if (affected > 0) {
            com.zsubera.jpa.softdelete.SoftDeleteBulkExecutor.publishEvent(entityClass, affected);
        }
        return affected;
    }

    /**
     * 覆写接口默认的 merge 方法，使用注入的 EntityManager 而非
     * {@code EntityManagerHelper.getTransactionalEntityManager()}，支持无事务环境。
     *
     * <p>
     * {@link com.zsubera.jpa.repository.MyJpaRepository#merge} 接口默认方法在无活动事务时抛出
     * {@code IllegalStateException}。此实现使用 Spring 注入的 EntityManager 代理，
     * 由 {@link com.zsubera.jpa.update.BulkTransactionHelper} 自动管理事务。
     */
    @Override
    public int merge(java.util.function.Consumer<com.zsubera.jpa.update.MergeSpec<T>> config) {
        if (config == null) {
            throw new IllegalArgumentException("config must not be null");
        }
        Class<T> entityClass = domainClass;
        com.zsubera.jpa.update.MergeSpec<T> spec = new com.zsubera.jpa.update.MergeSpec<>(entityClass);
        config.accept(spec);
        jakarta.persistence.EntityManager em = this.entityManager;
        int affected = spec.executeInTransaction(em);
        if (affected > 0) {
            com.zsubera.jpa.softdelete.SoftDeleteBulkExecutor.publishEvent(entityClass, affected);
        }
        return affected;
    }

    /**
     * 覆写接口默认的 execute(UpdateSpec) 方法，使用注入的 EntityManager 而非
     * {@code EntityManagerHelper.getTransactionalEntityManager()}，支持无事务环境。
     */
    @Override
    public int execute(com.zsubera.jpa.update.UpdateSpec<T> spec) {
        if (spec == null) {
            throw new IllegalArgumentException("spec must not be null");
        }
        jakarta.persistence.EntityManager em = this.entityManager;
        // 不手动添加软删除过滤条件 — UpdateSpec.buildPredicates() 已自动注入，
        // 重复添加会导致 WHERE 子句中出现两次 deleted = FALSE。
        int affected = spec.executeInTransaction(em);
        if (affected > 0) {
            com.zsubera.jpa.softdelete.SoftDeleteBulkExecutor.publishEvent(domainClass, affected);
        }
        return affected;
    }

    /**
     * 覆写接口默认的 execute(DeleteSpec) 方法，使用注入的 EntityManager 而非
     * {@code EntityManagerHelper.getTransactionalEntityManager()}，支持无事务环境。
     */
    @Override
    public int execute(com.zsubera.jpa.update.DeleteSpec<T> spec) {
        if (spec == null) {
            throw new IllegalArgumentException("spec must not be null");
        }
        jakarta.persistence.EntityManager em = this.entityManager;
        String sf = this.softDeleteFieldName;
        int affected;
        if (sf != null && shouldApplySoftDeleteFilter()) {
            java.lang.reflect.Field field = com.zsubera.jpa.softdelete.SoftDeleteHelper.getField(domainClass, sf);
            if (field == null) {
                throw new IllegalStateException("SoftDelete field '" + sf + "' not found on " + domainClass.getName()
                    + ". The field may have been removed or renamed.");
            }
            com.zsubera.jpa.annotation.SoftDelete annotation =
                field.getAnnotation(com.zsubera.jpa.annotation.SoftDelete.class);
            com.zsubera.jpa.softdelete.SoftDeleteHelper.ResolvedDeletedValue resolved =
                com.zsubera.jpa.softdelete.SoftDeleteHelper.resolveDeletedValue(domainClass, field, annotation);
            Object deletedVal = resolved.booleanField() ? Boolean.TRUE : resolved.dbValue();
            String tsField = annotation.deletedTimestampField();
            affected = spec.executeAsSoftDeleteInTransaction(em, sf, deletedVal,
                tsField != null && !tsField.isEmpty() ? tsField : null);
        } else if (sf != null && shouldBlockHardDelete()) {
            throw new IllegalStateException("Hard DELETE on " + domainClass.getSimpleName()
                + " is blocked because the entity has a @SoftDelete field. "
                + "Set myjpa-plus.soft-delete.auto-filter=false and "
                + "myjpa-plus.soft-delete.block-unconditional-delete=false to allow this operation.");
        } else {
            affected = spec.executeInTransaction(em);
        }
        if (affected > 0) {
            com.zsubera.jpa.softdelete.SoftDeleteBulkExecutor.publishEvent(domainClass, affected);
        }
        return affected;
    }

    /**
     * 覆写接口默认的 execute(MergeSpec) 方法，使用注入的 EntityManager 而非
     * {@code EntityManagerHelper.getTransactionalEntityManager()}，支持无事务环境。
     */
    @Override
    public int execute(com.zsubera.jpa.update.MergeSpec<T> spec) {
        if (spec == null) {
            throw new IllegalArgumentException("spec must not be null");
        }
        int affected = spec.executeInTransaction(this.entityManager);
        if (affected > 0) {
            com.zsubera.jpa.softdelete.SoftDeleteBulkExecutor.publishEvent(domainClass, affected);
        }
        return affected;
    }
}
