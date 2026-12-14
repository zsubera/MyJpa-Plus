package com.zsubera.jpa.util;

import com.zsubera.jpa.spec.QuerySpec;
import com.zsubera.jpa.graph.GraphPath;
import com.zsubera.jpa.spec.SFunction;
import com.zsubera.jpa.util.LambdaUtils;
import jakarta.persistence.AttributeNode;
import jakarta.persistence.EntityGraph;
import jakarta.persistence.EntityManager;
import jakarta.persistence.Subgraph;
import jakarta.persistence.TypedQuery;
import java.util.HashMap;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 用于与 {@link QuerySpec} 配合动态构建和应用 JPA {@link EntityGraph} 抓取策略的辅助类。
 *
 * <p>
 * JPA {@link EntityGraph} 允许声明式地指定查询时需要急切加载的关联关系， 提供了 {@code FETCH JOIN} 的替代方案，并支持在多个查询间复用。
 *
 * <p>
 * <strong>线程安全说明：</strong>此类<b>非线程安全</b>。{@code attributePaths} 和 {@code loadGraphType} 字段在构建期间被修改， 因此不能在多线程环境中并发使用同一个
 * {@code EntityGraphHelper} 实例。每个线程应使用独立的实例。
 *
 * <p>
 * 使用示例：
 *
 * <pre>{@code
 * // 创建一个抓取 'roles' 和 'roles.permissions' 的实体图
 * EntityGraphHelper<User> graph = EntityGraphHelper.forEntity(User.class).add("roles").add("roles.permissions");
 *
 * // 使用 nest() 方法进行链式嵌套（等价于上面的写法）
 * EntityGraphHelper<User> graph = EntityGraphHelper.forEntity(User.class).add("roles").nest("permissions");
 *
 * // 为仓库调用构建查询提示：
 * Map<String, Object> hints = graph.toHints(entityManager);
 * List<User> users = repository.findAll(spec, hints);
 * }</pre>
 */
public final class EntityGraphHelper<T> {

    private static final Logger log = LoggerFactory.getLogger(EntityGraphHelper.class);

    /** JPA 查询提示键，用于 fetchgraph 模式。 */
    public static final String HINT_FETCHGRAPH = "jakarta.persistence.fetchgraph";

    /** JPA 查询提示键，用于 loadgraph 模式。 */
    public static final String HINT_LOADGRAPH = "jakarta.persistence.loadgraph";

    private final Class<T> entityClass;
    /** ponytail: 非线程安全 — 每个线程/请求应使用独立实例。 */
    private final Map<String, String[]> attributePaths = new HashMap<>();
    private boolean loadGraphType = false;
    private String lastAddedPath = null;

    private EntityGraphHelper(Class<T> entityClass) {
        this.entityClass = entityClass;
    }

    /**
     * 为指定实体类创建新的 {@code EntityGraphHelper} 实例。
     *
     * @param entityClass 实体类
     * @param <T> 实体类型
     * @return 新的 EntityGraphHelper 实例
     */
    public static <T> EntityGraphHelper<T> forEntity(Class<T> entityClass) {
        if (entityClass == null) {
            throw new IllegalArgumentException("entityClass must not be null");
        }
        return new EntityGraphHelper<>(entityClass);
    }

    /**
     * 设置图类型为 LOAD（提示 JPA 在已有的急切加载属性之外，额外急切加载指定属性）。
     */
    public EntityGraphHelper<T> loadGraph() {
        this.loadGraphType = true;
        return this;
    }

    /**
     * 设置图类型为 FETCH（仅急切加载指定属性，其余属性延迟加载）。此为默认行为。
     */
    public EntityGraphHelper<T> fetchGraph() {
        this.loadGraphType = false;
        return this;
    }

    /**
     * 向实体图添加单个属性路径。支持点号表示法的嵌套路径：{@code "roles.permissions"}。
     *
     * @param attributePath 属性路径（例如 "roles"、"customer.address"）
     * @return 当前实例，支持链式调用
     */
    public EntityGraphHelper<T> add(String attributePath) {
        if (attributePath == null || attributePath.isEmpty()) {
            throw new IllegalArgumentException("attributePath must not be null or empty");
        }
        int dotIndex = attributePath.indexOf('.');
        if (dotIndex > 0) {
            String root = attributePath.substring(0, dotIndex);
            String subpath = attributePath.substring(dotIndex + 1);
            attributePaths.merge(root, new String[] {subpath}, (old, val) -> {
                // 追加前检查子路径是否重复或前缀冲突：
                // - 如果新 subpath 是已有路径的前缀（如 add("A.B.C") 后 add("A.B")），跳过
                // - 如果已有路径是新 subpath 的前缀（如 add("A.B") 后 add("A.B.C")），移除旧的短路径
                // 否则追加新子路径。
                boolean subpathIsPrefix = false;
                java.util.List<String> filtered = new java.util.ArrayList<>(old.length);
                for (String existing : old) {
                    if (existing.equals(subpath)) {
                        return old; // 完全重复，跳过
                    }
                    if (subpath.startsWith(existing + ".")) {
                        // 新路径更深，移除旧的短前缀路径
                        continue;
                    }
                    if (existing.startsWith(subpath + ".")) {
                        // 旧路径更深，新路径是前缀，跳过添加
                        subpathIsPrefix = true;
                    }
                    filtered.add(existing);
                }
                if (subpathIsPrefix) {
                    return filtered.isEmpty() ? old : filtered.toArray(new String[0]);
                }
                filtered.add(subpath);
                return filtered.toArray(new String[0]);
            });
        } else {
            // 使用 merge 而非 put 以保留已有的子路径
            // 例如：先 add("roles.permissions") 再 add("roles") 应保留 "permissions"
            attributePaths.merge(attributePath, new String[0], (old, val) -> old);
        }
        lastAddedPath = attributePath;
        return this;
    }

    /**
     * 向实体图添加多个属性路径。
     *
     * @param attributePaths 一个或多个属性路径
     * @return 当前实例，支持链式调用
     */
    public EntityGraphHelper<T> addAll(String... attributePaths) {
        if (attributePaths == null || attributePaths.length == 0) {
            throw new IllegalArgumentException("attributePaths must not be null or empty");
        }
        for (String path : attributePaths) {
            add(path);
        }
        // 批量添加后"最后路径"不明确，清空以免后续 nestAfter/nestField 静默下钻到最后一个属性
        lastAddedPath = null;
        return this;
    }


    /**
     * 移除指定的属性路径。
     *
     * @param attributePath 要移除的属性路径
     * @return 当前实例，支持链式调用
     * @throws IllegalArgumentException 如果 attributePath 为 null 或空
     */
    public EntityGraphHelper<T> remove(String attributePath) {
        if (attributePath == null || attributePath.isEmpty()) {
            throw new IllegalArgumentException("attributePath must not be null or empty");
        }
        attributePaths.remove(attributePath);
        if (attributePath.equals(lastAddedPath)) {
            lastAddedPath = null;
        }
        return this;
    }

    /**
     * 清除所有属性路径。
     *
     * @return 当前实例，支持链式调用
     */
    public EntityGraphHelper<T> clear() {
        attributePaths.clear();
        lastAddedPath = null;
        return this;
    }

    /**
     * 在上一次添加的路径基础上进行嵌套。等价于 {@code add("parent.child")} 的链式写法。
     *
     * <p>
     * 示例：
     *
     * <pre>{@code
     * // 传统写法
     * graph.add("roles").add("roles.permissions").add("roles.permissions.menu");
     *
     * // 链式嵌套写法（等价）
     * graph.add("roles").nest("permissions").nest("menu");
     * }</pre>
     *
     * @param attributeName 嵌套的属性名称
     * @return 当前实例，支持链式调用
     * @throws IllegalStateException 如果没有先前的路径可嵌套
     * @throws IllegalArgumentException 如果 attributeName 为 null 或空
     */
    public EntityGraphHelper<T> nest(String attributeName) {
        if (lastAddedPath == null) {
            throw new IllegalStateException("No previous path to nest from. Call add() first.");
        }
        if (attributeName == null || attributeName.isEmpty()) {
            throw new IllegalArgumentException("attributeName must not be null or empty");
        }
        String nestedPath = lastAddedPath + "." + attributeName;
        add(nestedPath);
        return this;
    }

    /**
     * 向实体图添加单个属性（Lambda 版本，类型安全）。
     *
     * <p>与 {@link #add(String)} 等价，但属性名由方法引用推导，重命名字段时编译器会报错：</p>
     *
     * <pre>{@code
     * EntityGraphHelper.forEntity(Order.class)
     *     .add(Order::getCustomer)
     *     .add(Order::getItems);
     * }</pre>
     *
     * @param attribute 实体属性方法引用（如 {@code Order::getCustomer}）
     * @param <R> 属性类型
     * @return 当前实例，支持链式调用
     * @throws IllegalArgumentException 如果 attribute 为 null 或无法解析出属性名
     */
    public <R> EntityGraphHelper<T> add(SFunction<T, R> attribute) {
        return add(resolveAttributeName(attribute, false));
    }

    /**
     * 向实体图添加多个属性（Lambda 版本，类型安全）。
     *
     * <p>与 {@link #addAll(String...)} 分开命名，避免两者在可变参数调用下产生重载歧义。</p>
     *
     * @param attributes 实体属性方法引用
     * @param <R> 属性类型
     * @return 当前实例，支持链式调用
     */
    @SafeVarargs
    public final <R> EntityGraphHelper<T> addAllFields(SFunction<T, R>... attributes) {
        if (attributes == null || attributes.length == 0) {
            throw new IllegalArgumentException("attributes must not be null or empty");
        }
        for (SFunction<T, R> attribute : attributes) {
            add(attribute);
        }
        lastAddedPath = null;
        return this;
    }


    /**
     * 向实体图添加嵌套属性：父关联用 Lambda 指定，子属性用属性名。
     *
     * <p>为什么子属性不能用方法引用：Java 的方法引用在 {@code SFunction<?, ?>} 这类
     * 通配符形参下无法推断参数类型（编译报"方法引用无效"），而用具体 {@code P} 又会在
     * 链式调用中被上一次推断带偏。因此父关联用 Lambda（可校验、可重构），子属性用
     * 属性名字符串，并在构建时做父关联类型校验。</p>
     *
     * <pre>{@code
     * EntityGraphHelper.forEntity(SysRole.class)
     *     .add(SysRole::getRoleMenus)
     *     .nest(SysRole::getRoleMenus, "menu")      // → "roleMenus.menu"
     *     .add(SysRole::getUserRoles);
     * }</pre>
     *
     * @param parent        父关联属性（如 SysRole::getRoleMenus，必须是关联）
     * @param attrPath      父实体上的属性名（支持点号继续下钻，如 "menu.perms"）
     * @return 当前实例，支持链式调用
     * @throws IllegalArgumentException 父属性不存在或不是关联
     */
    public EntityGraphHelper<T> nest(SFunction<T, ?> parent, String attrPath) {
        if (parent == null || attrPath == null || attrPath.isEmpty()) {
            throw new IllegalArgumentException("parent and attrPath must not be null or empty");
        }
        String parentPath = LambdaUtils.getPropertyName(parent);
        Class<?> declared = resolveAssociationTarget(entityClass, parentPath);
        if (declared == null) {
            throw new IllegalArgumentException("Attribute '" + parentPath + "' is not an association on "
                + entityClass.getSimpleName());
        }
        add(parentPath + "." + attrPath);
        return this;
    }

    /**
     * 向实体图添加嵌套属性（链式简写，从"上一次 add/nest 的路径"继续下钻）。
     *
     * <pre>{@code
     * helper.add("parent").nestAfter("category");   // → parent.category
     * }</pre>
     *
     * <p><strong>注意</strong>：连续批量添加（{@link #addAll} / {@link #addAllFields}）之后
     * "最后路径"不明确，框架会清空它，此时本方法抛 {@link IllegalStateException}，
     * 请改用 {@link #nest(SFunction, String)} 显式指定父关联。</p>
     *
     * @param attributeName 嵌套属性名（支持点号继续下钻，如 {@code "category.name"}）
     * @return 当前实例，支持链式调用
     * @throws IllegalStateException    没有可下钻的明确父路径
     * @throws IllegalArgumentException 属性名为空
     */
    public EntityGraphHelper<T> nestAfter(String attributeName) {
        if (lastAddedPath == null) {
            throw new IllegalStateException("No unambiguous previous path to nest from. "
                + "Call add(path) first, or use nest(parent, attrPath) to specify the parent explicitly.");
        }
        if (attributeName == null || attributeName.isEmpty()) {
            throw new IllegalArgumentException("attributeName must not be null or empty");
        }
        return nest(attributeName);
    }

    /**
     * @deprecated 命名与 {@code nest(...)} 系列不一致且易与 {@code nest(null)} 混淆，请使用
     *             {@link #nestAfter(String)}。
     */
    @Deprecated(since = "1.3.12", forRemoval = true)
    public <R> EntityGraphHelper<T> nestField(SFunction<R, ?> attribute) {
        if (attribute == null) {
            throw new IllegalArgumentException("attribute must not be null");
        }
        return nestAfter(LambdaUtils.getPropertyName(attribute));
    }

    /**
     * 用类型安全的 {@link GraphPath} 添加属性（支持多级嵌套）。
     *
     * <pre>{@code
     * GraphPath<SysRole, SysMenu> path = GraphPath.of(SysRole.class)
     *         .then(SysRole::getRoleMenus)
     *         .then(SysRoleMenu::getMenu);
     * EntityGraphHelper.forEntity(SysRole.class).add(path);
     * }</pre>
     *
     * @param path 从本实体出发的路径
     * @param <E>  路径末端类型
     * @return 当前实例，支持链式调用
     * @throws IllegalArgumentException 路径为空、根类型不匹配
     */
    public <E> EntityGraphHelper<T> add(GraphPath<T, E> path) {
        if (path == null) {
            throw new IllegalArgumentException("path must not be null");
        }
        if (path.isEmpty()) {
            throw new IllegalArgumentException("path must contain at least one segment");
        }
        if (!path.rootType().equals(entityClass)) {
            throw new IllegalArgumentException("path root " + path.rootType().getName()
                + " does not match entity " + entityClass.getName());
        }
        add(path.attributePath());
        return this;
    }

    /**
     * 校验属性是否为本实体的可加载关联（用于快速失败，避免图里写了非法路径到运行时才报错）。
     *
     * <p>仅校验第一层；嵌套子路径由 JPA 在构建 {@link EntityGraph} 时校验。</p>
     *
     * @param attribute 属性方法引用
     * @return 当前实例，支持链式调用
     * @throws IllegalArgumentException 属性不存在或不是关联类型
     */
    public <R> EntityGraphHelper<T> requireAssociation(SFunction<T, R> attribute) {
        resolveAttributeName(attribute, true);
        return this;
    }

    /**
     * 从方法引用解析属性名；{@code requireAssociation=true} 时额外校验必须是关联属性
     * （@OneToOne / @OneToMany / @ManyToOne / @ManyToMany）。
     */
    private <R> String resolveAttributeName(SFunction<T, R> attribute, boolean requireAssociation) {
        if (attribute == null) {
            throw new IllegalArgumentException("attribute must not be null");
        }
        String name = LambdaUtils.getPropertyName(attribute);
        if (requireAssociation) {
            try {
                java.lang.reflect.Field field = findField(entityClass, name);
                boolean association = field.isAnnotationPresent(jakarta.persistence.OneToMany.class)
                    || field.isAnnotationPresent(jakarta.persistence.ManyToOne.class)
                    || field.isAnnotationPresent(jakarta.persistence.OneToOne.class)
                    || field.isAnnotationPresent(jakarta.persistence.ManyToMany.class);
                if (!association) {
                    throw new IllegalArgumentException(
                        "Attribute '" + name + "' of " + entityClass.getSimpleName()
                            + " is not an association (@OneToMany/@ManyToOne/@OneToOne/@ManyToMany)");
                }
            } catch (NoSuchFieldException e) {
                throw new IllegalArgumentException(
                    "Attribute '" + name + "' not found on " + entityClass.getSimpleName(), e);
            }
        }
        return name;
    }

    /**
     * 解析本实体某关联属性的目标类型（取集合/单值泛型实参）。
     * 解析不出来时返回 null（不阻断，交给 JPA 校验）。
     */
    @SuppressWarnings("unchecked")
    private static Class<?> resolveAssociationTarget(Class<?> entityClass, String attributePath) {
        try {
            java.lang.reflect.Field field = findField(entityClass, attributePath);
            boolean association = field.isAnnotationPresent(jakarta.persistence.OneToMany.class)
                || field.isAnnotationPresent(jakarta.persistence.ManyToOne.class)
                || field.isAnnotationPresent(jakarta.persistence.OneToOne.class)
                || field.isAnnotationPresent(jakarta.persistence.ManyToMany.class);
            if (!association) {
                // 基本类型/嵌入字段不能作为图容器，返回 null 让调用方给出明确错误
                return null;
            }
            java.lang.reflect.Type generic = field.getGenericType();
            if (generic instanceof java.lang.reflect.ParameterizedType pt) {
                java.lang.reflect.Type arg = pt.getActualTypeArguments()[0];
                if (arg instanceof java.lang.Class<?> c) {
                    return c;
                }
            }
            if (field.getType() != null && !field.getType().isPrimitive()) {
                return field.getType();
            }
        } catch (NoSuchFieldException e) {
            throw new IllegalArgumentException(
                "Attribute '" + attributePath + "' not found on " + entityClass.getSimpleName(), e);
        }
        return null;
    }

    /** 沿继承链查找字段（支持 @MappedSuperclass 的父类字段）。 */
    private static java.lang.reflect.Field findField(Class<?> type, String name) throws NoSuchFieldException {
        Class<?> current = type;
        while (current != null && current != Object.class) {
            try {
                return current.getDeclaredField(name);
            } catch (NoSuchFieldException ignored) {
                current = current.getSuperclass();
            }
        }
        throw new NoSuchFieldException(type.getName() + "." + name);
    }

    /**
     * 将此实体图应用到指定的 {@link TypedQuery}。
     *
     * @param query 要应用实体图的类型化查询
     * @param em 用于创建实体图的 EntityManager
     * @param <R> 查询结果类型
     * @return 应用了实体图提示的同一查询对象
     */
    public <R> TypedQuery<R> apply(TypedQuery<R> query, EntityManager em) {
        if (attributePaths.isEmpty()) {
            return query;
        }
        EntityGraph<T> graph = buildGraph(em);
        query.setHint(getHintName(), graph);
        if (log.isDebugEnabled()) {
            log.debug("Applied {} entity graph with {} attributes to query", getHintName(), attributePaths.keySet());
        }
        return query;
    }

    /**
     * 将此实体图转换为 JPA 查询提示映射，用于支持 hints 参数的 Repository 查询方法（例如通过 {@code @QueryHints}）。
     *
     * @param em EntityManager
     * @return 包含实体图的 JPA 查询提示映射
     */
    public Map<String, Object> toHints(EntityManager em) {
        Map<String, Object> hints = new HashMap<>();
        if (!attributePaths.isEmpty()) {
            EntityGraph<T> graph = buildGraph(em);
            hints.put(getHintName(), graph);
        }
        return hints;
    }

    /**
     * 递归添加属性节点到子图，支持多级嵌套路径如 "b.c.d"。
     *
     * @param subgraph 子图
     * @param path 属性路径
     */
    /**
     * 递归添加属性节点到子图，支持多级嵌套路径如 "b.c.d"。
     *
     * <p>
     * 当两条路径共享中间前缀时（如 "roles.permissions.x" 和 "roles.permissions.y"），
     * 该方法会复用已存在的子图而非重复创建。JPA 规范要求重复添加同名子图时抛出
     * {@link IllegalArgumentException}，但 Hibernate 实现会返回已存在的子图。
     * 此处通过 try-catch 兼容两种行为。
     *
     * @param subgraph 子图
     * @param path 属性路径
     */
    @SuppressWarnings("unchecked")
    private void addAttributeNodeRecursive(Subgraph<Object> subgraph, String path) {
        int dotIndex = path.indexOf('.');
        if (dotIndex > 0) {
            String root = path.substring(0, dotIndex);
            String remaining = path.substring(dotIndex + 1);
            Subgraph<Object> nested;
            try {
                nested = subgraph.addSubgraph(root);
            } catch (IllegalArgumentException e) {
                // JPA spec: addSubgraph throws if subgraph already exists.
                // Hibernate: returns existing subgraph. Handle both.
                nested = findExistingSubgraph(subgraph, root);
                if (nested == null) {
                    throw e;
                }
            }
            addAttributeNodeRecursive(nested, remaining);
        } else {
            subgraph.addAttributeNodes(path);
        }
    }

    /**
     * 在已有属性节点中查找指定名称的子图。
     *
     * @param subgraph 父子图
     * @param name 属性名称
     * @return 已存在的子图，若未找到返回 null
     */
    @SuppressWarnings({"unchecked", "rawtypes"})
    private Subgraph<Object> findExistingSubgraph(Subgraph<Object> subgraph, String name) {
        for (AttributeNode node : subgraph.getAttributeNodes()) {
            if (name.equals(node.getAttributeName())) {
                java.util.Map subgraphs = node.getSubgraphs();
                if (!subgraphs.isEmpty()) {
                    return (Subgraph<Object>)subgraphs.values().iterator().next();
                }
            }
        }
        return null;
    }

    /**
     * 构建并返回 JPA {@link EntityGraph}。
     *
     * @param em 用于创建图的 EntityManager
     * @return 构建的实体图
     */
    public EntityGraph<T> buildGraph(EntityManager em) {
        EntityGraph<T> graph = em.createEntityGraph(entityClass);

        for (Map.Entry<String, String[]> entry : attributePaths.entrySet()) {
            String attributeName = entry.getKey();
            String[] subpaths = entry.getValue();

            if (subpaths.length == 0) {
                graph.addAttributeNodes(attributeName);
            } else {
                Subgraph<Object> subgraph = graph.addSubgraph(attributeName);
                for (String subpath : subpaths) {
                    // 支持多级嵌套路径，如 "b.c.d"
                    addAttributeNodeRecursive(subgraph, subpath);
                }
            }
        }

        if (log.isDebugEnabled()) {
            log.debug("Built {} entity graph for {}: {}", getHintName(), entityClass.getSimpleName(),
                attributePaths.keySet());
        }
        return graph;
    }

    /**
     * 返回当前图类型的 JPA 提示键。
     *
     * <ul>
     * <li>FETCH 图: {@code jakarta.persistence.fetchgraph}
     * <li>LOAD 图: {@code jakarta.persistence.loadgraph}
     * </ul>
     *
     * @return JPA 提示键
     */
    public String getHintName() {
        return loadGraphType ? HINT_LOADGRAPH : HINT_FETCHGRAPH;
    }

    /**
     * 将元素追加到数组末尾，返回新数组。
     *
     * @param old 原数组
     * @param element 要追加的元素
     * @return 包含新元素的新数组
     */
    private static String[] appendToArray(String[] old, String element) {
        String[] combined = new String[old.length + 1];
        System.arraycopy(old, 0, combined, 0, old.length);
        combined[old.length] = element;
        return combined;
    }
}
