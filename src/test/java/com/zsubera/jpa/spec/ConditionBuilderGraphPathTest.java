package com.zsubera.jpa.spec;

import static org.junit.jupiter.api.Assertions.*;

import com.zsubera.jpa.graph.GraphPath;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * {@link ConditionBuilder#where(GraphPath, Object)} 与
 * {@link ConditionBuilder#whereLike(GraphPath, String)} 的行为测试。
 *
 * <p>固化语义：路径前 N-1 段转为逐层嵌套的 INNER JOIN，<b>最后一段作为条件字段</b>挂在最深一层
 * JOIN 内；单段路径不产生 JOIN，条件直接挂在根实体上。</p>
 */
class ConditionBuilderGraphPathTest {

    // ---- 测试实体 ----

    static class Role {
        private Long id;
        private String code;
        private Set<RoleMenu> roleMenus;

        public Long getId() {
            return id;
        }

        public String getCode() {
            return code;
        }

        public Set<RoleMenu> getRoleMenus() {
            return roleMenus;
        }
    }

    static class RoleMenu {
        private String name;
        private Menu menu;

        public String getName() {
            return name;
        }

        public Menu getMenu() {
            return menu;
        }
    }

    static class Menu {
        private String name;

        public String getName() {
            return name;
        }
    }

    private static GraphPath<Role, String> roleMenuNamePath() {
        return GraphPath.of(Role.class).then(Role::getRoleMenus, RoleMenu.class).then(RoleMenu::getName);
    }

    private static GraphPath<Role, String> menuNamePath() {
        return GraphPath.of(Role.class).then(Role::getRoleMenus, RoleMenu.class).then(RoleMenu::getMenu)
            .then(Menu::getName);
    }

    // ---- where: 单段路径 ----

    @Test
    void where_singleSegmentPath_addsConditionOnRootWithoutJoin() {
        QuerySpec<Role> spec = new QuerySpec<>();
        spec.where(GraphPath.of(Role.class).then(Role::getId), 1L);

        List<ConditionNode> conditions = spec.conditions();
        assertEquals(1, conditions.size());
        assertInstanceOf(ConditionNode.SimpleNode.class, conditions.get(0));
        ConditionNode.SimpleNode node = (ConditionNode.SimpleNode)conditions.get(0);
        assertEquals("id", node.fieldName);
        assertEquals(ConditionNode.Op.EQ, node.op);
        assertEquals(1L, node.value);
    }

    // ---- where: 多段路径 ----

    @Test
    void where_multiSegmentPath_buildsJoinWithLeafInside() {
        QuerySpec<Role> spec = new QuerySpec<>();
        spec.where(roleMenuNamePath(), "Dashboard");

        List<ConditionNode> conditions = spec.conditions();
        assertEquals(1, conditions.size());
        assertInstanceOf(ConditionNode.JoinNode.class, conditions.get(0));
        ConditionNode.JoinNode join = (ConditionNode.JoinNode)conditions.get(0);
        assertEquals("roleMenus", join.fieldName);
        assertEquals(ConditionNode.JoinType.INNER, join.joinType);
        assertEquals(1, join.innerConditions.size());
        assertInstanceOf(ConditionNode.SimpleNode.class, join.innerConditions.get(0));
        ConditionNode.SimpleNode leaf = (ConditionNode.SimpleNode)join.innerConditions.get(0);
        assertEquals("name", leaf.fieldName);
        assertEquals(ConditionNode.Op.EQ, leaf.op);
        assertEquals("Dashboard", leaf.value);
    }

    @Test
    void where_threeSegmentPath_nestsJoinsLayerByLayer() {
        QuerySpec<Role> spec = new QuerySpec<>();
        spec.where(menuNamePath(), "admin");

        ConditionNode.JoinNode outer = (ConditionNode.JoinNode)spec.conditions().get(0);
        assertEquals("roleMenus", outer.fieldName);
        assertEquals(1, outer.innerConditions.size());
        assertInstanceOf(ConditionNode.JoinNode.class, outer.innerConditions.get(0));
        ConditionNode.JoinNode inner = (ConditionNode.JoinNode)outer.innerConditions.get(0);
        assertEquals("menu", inner.fieldName);
        assertEquals(ConditionNode.JoinType.INNER, inner.joinType);
        assertEquals(1, inner.innerConditions.size());
        ConditionNode.SimpleNode leaf = (ConditionNode.SimpleNode)inner.innerConditions.get(0);
        assertEquals("name", leaf.fieldName);
        assertEquals(ConditionNode.Op.EQ, leaf.op);
        assertEquals("admin", leaf.value);
    }

    @Test
    void where_nullValue_resolvesToIsNullLikeEq() {
        QuerySpec<Role> spec = new QuerySpec<>();
        spec.where(GraphPath.of(Role.class).then(Role::getCode), null);

        ConditionNode.SimpleNode node = (ConditionNode.SimpleNode)spec.conditions().get(0);
        assertEquals("code", node.fieldName);
        assertEquals(ConditionNode.Op.EQ, node.op);
        assertNull(node.value); // Op.EQ.resolve 对 null 值生成 cb.isNull，与 eq(field, null) 语义一致
    }

    // ---- whereLike ----

    @Test
    void whereLike_setsLikeOpAndKeepsValueAsIs() {
        QuerySpec<Role> spec = new QuerySpec<>();
        spec.whereLike(roleMenuNamePath(), "%adm%");

        ConditionNode.JoinNode join = (ConditionNode.JoinNode)spec.conditions().get(0);
        assertEquals("roleMenus", join.fieldName);
        ConditionNode.SimpleNode leaf = (ConditionNode.SimpleNode)join.innerConditions.get(0);
        assertEquals("name", leaf.fieldName);
        assertEquals(ConditionNode.Op.LIKE, leaf.op);
        assertEquals("%adm%", leaf.value);
    }

    // ---- 异常 ----

    @Test
    void where_nullPath_throws() {
        QuerySpec<Role> spec = new QuerySpec<>();
        assertThrows(IllegalArgumentException.class, () -> spec.where((GraphPath<Role, ?>)null, "x"));
        assertThrows(IllegalArgumentException.class, () -> spec.whereLike(null, "x"));
    }

    @Test
    void where_emptyPath_throws() {
        QuerySpec<Role> spec = new QuerySpec<>();
        GraphPath<Role, Role> empty = GraphPath.of(Role.class);
        assertThrows(IllegalArgumentException.class, () -> spec.where(empty, "x"));
        assertThrows(IllegalArgumentException.class, () -> spec.whereLike(empty, "x"));
    }

    // ---- 连续调用 / 重复路径 ----

    @Test
    void where_consecutiveCalls_eachAttachAtRootAndResetCursor() {
        QuerySpec<Role> spec = new QuerySpec<>();
        spec.where(roleMenuNamePath(), "a");
        spec.where(menuNamePath(), "b");

        List<ConditionNode> conditions = spec.conditions();
        assertEquals(2, conditions.size());
        ConditionNode.JoinNode first = (ConditionNode.JoinNode)conditions.get(0);
        ConditionNode.JoinNode second = (ConditionNode.JoinNode)conditions.get(1);
        assertEquals("roleMenus", first.fieldName);
        assertEquals("roleMenus", second.fieldName);
        // 第二个路径独立成树，不会嵌进第一个 JOIN（addPathLeaf 已复位游标）
        assertEquals(1, first.innerConditions.size());
        assertInstanceOf(ConditionNode.SimpleNode.class, first.innerConditions.get(0));
        assertInstanceOf(ConditionNode.JoinNode.class, second.innerConditions.get(0));
        ConditionNode.JoinNode nested = (ConditionNode.JoinNode)second.innerConditions.get(0);
        assertEquals("menu", nested.fieldName);
    }

    @Test
    void where_samePathTwice_appendsNewJoinEachTime() {
        // 记录当前行为：路径模式不做 JOIN 复用，同一路径重复 where 会在根层追加两个 JoinNode
        QuerySpec<Role> spec = new QuerySpec<>();
        spec.where(roleMenuNamePath(), "a");
        spec.where(roleMenuNamePath(), "b");

        List<ConditionNode> conditions = spec.conditions();
        assertEquals(2, conditions.size());
        assertInstanceOf(ConditionNode.JoinNode.class, conditions.get(0));
        assertInstanceOf(ConditionNode.JoinNode.class, conditions.get(1));
        assertEquals(ConditionNode.Op.EQ,
            ((ConditionNode.SimpleNode)((ConditionNode.JoinNode)conditions.get(1)).innerConditions.get(0)).op);
    }
}
