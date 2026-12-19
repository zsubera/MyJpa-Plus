package com.zsubera.jpa.graph;

import com.zsubera.jpa.spec.SFunction;
import com.zsubera.jpa.util.LambdaUtils;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.List;

/**
 * 类型安全的实体图路径节点。
 *
 * <p>彻底解决"方法引用推不出父类型"的问题：Java 的方法引用能让编译器推断出
 * <strong>接收者类型</strong>，所以只要把"当前处在哪个实体上"编码进泛型参数 {@code E}，
 * 每一层 {@link #then(SFunction)} 都能在编译期做类型检查，无需再手写属性名字符串、
 * 也不需要显式传 {@code Class}。</p>
 *
 * <pre>{@code
 * // 一次声明，类型全程受控：SysRole → SysRoleMenu → SysMenu
 * GraphPath.of(SysRole.class)
 *         .then(SysRole::getRoleMenus, SysRoleMenu.class)  // Set<SysRoleMenu>：集合属性显式声明元素类型
 *         .then(SysRoleMenu::getMenu)                      // GraphPath<SysRole, SysMenu>
 *         .then(SysMenu::getName)                          // GraphPath<SysRole, String>
 *
 * // 加入实体图
 * EntityGraphHelper.forEntity(SysRole.class).add(path);
 *
 * // 同一套路径还能直接用于查询条件（前 N-1 段 JOIN，最后一段为条件字段）
 * repository.findAll(s -> s.where(path, "仪表盘"));
 * }</pre>
 *
 * <p>不可变对象，可安全复用与缓存。</p>
 *
 * @param <R> 根实体类型
 * @param <E> 当前所在实体类型（末端可能是非实体属性类型，如 String）
 */
public final class GraphPath<R, E> {

    private final Class<R> rootType;
    /** 从根开始的属性名链，如 ["roleMenus", "menu"]。 */
    private final List<String> segments;
    /** 当前所在类型。 */
    private final Class<E> currentType;

    private GraphPath(Class<R> rootType, List<String> segments, Class<E> currentType) {
        this.rootType = rootType;
        this.segments = Collections.unmodifiableList(segments);
        this.currentType = currentType;
    }

    /**
     * 从根实体开始创建空路径。
     *
     * @param rootType 根实体类
     * @param <R>      根实体类型
     * @return 空路径（段数为 0）
     */
    public static <R> GraphPath<R, R> of(Class<R> rootType) {
        if (rootType == null) {
            throw new IllegalArgumentException("rootType must not be null");
        }
        return new GraphPath<>(rootType, List.of(), rootType);
    }

    /**
     * 追加一层属性。
     *
     * <p>编译期：下一层泛型参数 {@code X} 即方法引用的<b>返回值类型</b>；运行时 {@code currentType}
     * 会把集合返回值展开为元素类型（用于归属校验）。因此对集合属性（如 {@code Set<SysRoleMenu>}），
     * 单参写法得到的编译期类型是 {@code Set<SysRoleMenu>}，无法继续链式调用下一层——
     * 需要继续链式时请使用两参的 {@link #then(SFunction, Class)}。</p>
     *
     * @param attribute 当前实体上的属性方法引用（{@code E::getX}）
     * @param <X>       下一层类型（方法引用的返回值类型）
     * @return 新路径节点
     * @throws IllegalArgumentException 属性为 null、或路径与根实体不匹配
     */
    public <X> GraphPath<R, X> then(SFunction<E, X> attribute) {
        if (attribute == null) {
            throw new IllegalArgumentException("attribute must not be null");
        }
        String name = LambdaUtils.getPropertyName(attribute);
        // 入参类型校验：防止把别的实体的方法引用拼到错误层级
        Class<?> declaredOwner = LambdaUtils.getDeclaringClass(attribute);
        if (declaredOwner != null && !declaredOwner.isAssignableFrom(currentType)) {
            throw new IllegalArgumentException("Attribute '" + name + "' is declared on " + declaredOwner.getName()
                + " but current path node is " + currentType.getName());
        }
        Class<?> resolved = LambdaUtils.getReturnElementType(attribute);
        List<String> next = new ArrayList<>(segments);
        next.add(name);
        @SuppressWarnings("unchecked")
        Class<X> typed = (Class<X>)(resolved != null ? resolved : Object.class);
        return new GraphPath<>(rootType, next, typed);
    }

    /**
     * 追加一层属性，<strong>集合关联也适用</strong>（推荐写法）。
     *
     * <p>Java 的泛型不允许把 {@code Set<SysRoleMenu>} 直接当成 {@code X} 的实参，因此集合属性
     * 用方法引用配合显式的元素类型声明：显式给出 {@code nextType} 后，编译器会把
     * {@code getChildren()} 的返回值与 {@code ? extends Collection<N>} 匹配，从而让
     * {@code E} 与 {@code N} 都被正确约束。</p>
     *
     * <pre>{@code
     * GraphPath.of(SysRole.class)
     *         .then(SysRole::getRoleMenus, SysRoleMenu.class)   // Set<SysRoleMenu> → SysRoleMenu
     *         .then(SysRoleMenu::getMenu);                      // 单值关联，无需声明
     * }</pre>
     *
     * @param attribute 关联属性方法引用（返回实体或实体集合）
     * @param nextType  下一层实体类型
     * @param <N>       下一层类型
     * @return 新路径节点
     */
    public <N> GraphPath<R, N> then(SFunction<E, ? extends Collection<N>> attribute, Class<N> nextType) {
        if (attribute == null || nextType == null) {
            throw new IllegalArgumentException("attribute and nextType must not be null");
        }
        String name = LambdaUtils.getPropertyName(attribute);
        Class<?> declaredOwner = LambdaUtils.getDeclaringClass(attribute);
        if (declaredOwner != null && !declaredOwner.isAssignableFrom(currentType)) {
            throw new IllegalArgumentException("Attribute '" + name + "' is declared on " + declaredOwner.getName()
                + " but current path node is " + currentType.getName());
        }
        Class<?> resolved = LambdaUtils.getReturnElementType(attribute);
        if (resolved != null && !nextType.isAssignableFrom(resolved) && !resolved.isAssignableFrom(nextType)) {
            throw new IllegalArgumentException("Collection element type of '" + name + "' is "
                + resolved.getSimpleName() + " but nextType is " + nextType.getSimpleName());
        }
        List<String> next = new ArrayList<>(segments);
        next.add(name);
        return new GraphPath<>(rootType, next, nextType);
    }

    /**
     * 追加多层属性，便于一次链式写下 {@code a.b.c}。
     *
     * @param attributes 连续层级的方法引用
     * @return 当前实例（可变式累积），便于在同一层级多次分支
     */
    @SafeVarargs
    public final GraphPath<R, E> thenAll(SFunction<?, ?>... attributes) {
        if (attributes == null || attributes.length == 0) {
            throw new IllegalArgumentException("attributes must not be null or empty");
        }
        GraphPath<R, ?> cursor = this;
        for (SFunction<?, ?> attribute : attributes) {
            cursor = cursor.append(attribute);
        }
        @SuppressWarnings("unchecked")
        GraphPath<R, E> result = (GraphPath<R, E>)cursor;
        return result;
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private GraphPath<R, ?> append(SFunction<?, ?> attribute) {
        return ((GraphPath)this).then(attribute);
    }

    /** 根实体类型。 */
    public Class<R> rootType() {
        return rootType;
    }

    /** 当前所在类型（末端属性可能是非实体，如 String）。 */
    public Class<E> currentType() {
        return currentType;
    }

    /** 属性名链（不可变）。 */
    public List<String> segments() {
        return segments;
    }

    /** 是否为空路径（尚未 then 过）。 */
    public boolean isEmpty() {
        return segments.isEmpty();
    }

    /** 点号拼接的属性路径，如 {@code "roleMenus.menu"}；空路径返回 {@code ""}。 */
    public String attributePath() {
        return String.join(".", segments);
    }

    @Override
    public String toString() {
        return rootType.getSimpleName() + (segments.isEmpty() ? "" : "#" + attributePath());
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) {
            return true;
        }
        if (!(o instanceof GraphPath<?, ?> other)) {
            return false;
        }
        return rootType.equals(other.rootType) && segments.equals(other.segments);
    }

    @Override
    public int hashCode() {
        return 31 * rootType.hashCode() + segments.hashCode();
    }
}
