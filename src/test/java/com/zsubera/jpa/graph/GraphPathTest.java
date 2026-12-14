package com.zsubera.jpa.graph;

import static org.junit.jupiter.api.Assertions.*;

import com.zsubera.jpa.spec.SFunction;
import com.zsubera.jpa.spec.TestApplication;
import com.zsubera.jpa.spec.TestEntity;
import com.zsubera.jpa.spec.ParentEntity;
import com.zsubera.jpa.util.EntityGraphHelper;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.test.context.ContextConfiguration;

/**
 * {@link GraphPath} 测试：验证"方法引用推不出父类型"的问题被彻底解决。
 */
@DataJpaTest
@org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase(
    replace = org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase.Replace.NONE)
@ContextConfiguration(classes = TestApplication.class)
class GraphPathTest {

    @PersistenceContext
    private EntityManager em;

    @Test
    void ofCreatesEmptyPath() {
        GraphPath<TestEntity, TestEntity> path = GraphPath.of(TestEntity.class);
        assertTrue(path.isEmpty());
        assertEquals(TestEntity.class, path.rootType());
        assertEquals(TestEntity.class, path.currentType());
        assertEquals("", path.attributePath());
    }

    @Test
    void ofNullThrows() {
        assertThrows(IllegalArgumentException.class, () -> GraphPath.of(null));
    }

    @Test
    void thenResolvesNextTypeFromReturnType() {
        GraphPath<TestEntity, ?> path = GraphPath.of(TestEntity.class)
            .then(TestEntity::getParent);
        assertEquals(List.of("parent"), path.segments());
        assertEquals("parent", path.attributePath());
        // 关键：下一层类型自动变成 ParentEntity，后续 then 会被编译器按 ParentEntity 校验
        assertEquals(ParentEntity.class, path.currentType());
    }

    @Test
    void thenResolvesCollectionElementType() {
        // ParentEntity::getChildren 返回 Set<TestEntity>，运行时类型应展开为 TestEntity
        GraphPath<ParentEntity, TestEntity> path = GraphPath.of(ParentEntity.class)
            .then(ParentEntity::getChildren, TestEntity.class);
        assertEquals(TestEntity.class, path.currentType());
        assertEquals("children", path.attributePath());
    }

    @Test
    void chainedThenBuildsNestedPath() {
        GraphPath<TestEntity, String> path = GraphPath.of(TestEntity.class)
            .<ParentEntity>then(TestEntity::getParent)
            .then(ParentEntity::getCategory);
        assertEquals("parent.category", path.attributePath());
        assertEquals(String.class, path.currentType());
    }

    @Test
    void thenNullThrows() {
        GraphPath<TestEntity, TestEntity> path = GraphPath.of(TestEntity.class);
        assertThrows(IllegalArgumentException.class, () -> path.then(null));
    }

    @Test
    void thenRejectsAttributeFromWrongEntity() {
        GraphPath<TestEntity, ParentEntity> path = GraphPath.of(TestEntity.class)
            .then(TestEntity::getParent);
        // 强行把 TestEntity 的方法引用塞进 ParentEntity 层（绕过编译期检查），运行时应被拒绝
        @SuppressWarnings({"unchecked", "rawtypes"})
        SFunction<ParentEntity, Object> wrong = (SFunction) (SFunction<TestEntity, Object>) TestEntity::getName;
        assertThrows(IllegalArgumentException.class, () -> path.then(wrong));
    }

    @Test
    void pathsAreImmutableAndValueComparable() {
        GraphPath<TestEntity, TestEntity> base = GraphPath.of(TestEntity.class);
        GraphPath<TestEntity, ParentEntity> a = base.then(TestEntity::getParent);
        // 原路径不受影响
        assertTrue(base.isEmpty());
        GraphPath<TestEntity, ParentEntity> b = GraphPath.of(TestEntity.class).then(TestEntity::getParent);
        assertEquals(a, b);
        assertEquals(a.hashCode(), b.hashCode());
    }

    @Test
    void entityGraphHelperAcceptsPath() {
        GraphPath<TestEntity, ParentEntity> path = GraphPath.of(TestEntity.class)
            .then(TestEntity::getParent);
        EntityGraphHelper<TestEntity> helper = EntityGraphHelper.forEntity(TestEntity.class).add(path);
        assertNotNull(helper.toHints(em));
    }

    @Test
    void entityGraphHelperRejectsEmptyPath() {
        EntityGraphHelper<TestEntity> helper = EntityGraphHelper.forEntity(TestEntity.class);
        assertThrows(IllegalArgumentException.class, () -> helper.add(GraphPath.of(TestEntity.class)));
    }

    @Test
    @SuppressWarnings({"unchecked", "rawtypes"})
    void entityGraphHelperRejectsWrongRoot() {
        // 泛型本身已经能在编译期拦住根类型不匹配的路径；
        // 这里用原始类型绕过编译期检查，验证运行期也有兜底校验。
        GraphPath wrongRoot = GraphPath.of(ParentEntity.class).then(ParentEntity::getChildren, TestEntity.class);
        EntityGraphHelper<TestEntity> helper = EntityGraphHelper.forEntity(TestEntity.class);
        assertThrows(IllegalArgumentException.class, () -> helper.add(wrongRoot));
    }

    @Test
    void toStringIsReadable() {
        GraphPath<TestEntity, String> path = GraphPath.of(TestEntity.class)
            .<ParentEntity>then(TestEntity::getParent)
            .then(ParentEntity::getCategory);
        assertEquals("TestEntity#parent.category", path.toString());
    }
}
