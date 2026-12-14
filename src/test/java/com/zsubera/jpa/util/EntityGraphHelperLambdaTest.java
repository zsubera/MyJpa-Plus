package com.zsubera.jpa.util;

import static org.junit.jupiter.api.Assertions.*;

import com.zsubera.jpa.spec.TestApplication;
import com.zsubera.jpa.spec.TestEntity;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.test.context.ContextConfiguration;

/**
 * EntityGraphHelper 的 Lambda 便捷入口测试（1.3.12 新增）。
 * 覆盖：add(SFunction)、addAll、requireAssociation、nest(parent, path)、nestAfter、
 * 以及"批量 add 后 lastAddedPath 被清空"的修复。
 */
@DataJpaTest
@org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase(
    replace = org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase.Replace.NONE)
@ContextConfiguration(classes = TestApplication.class)
class EntityGraphHelperLambdaTest {

    @PersistenceContext
    private EntityManager em;

    @Test
    void addWithLambdaAddsAttribute() {
        EntityGraphHelper<TestEntity> helper = EntityGraphHelper.forEntity(TestEntity.class)
            .add(TestEntity::getParent);
        assertTrue(helper.toHints(em).containsKey("javax.persistence.fetchgraph")
            || helper.toHints(em).containsKey("jakarta.persistence.fetchgraph"));
    }

    @Test
    void addNullLambdaThrows() {
        EntityGraphHelper<TestEntity> helper = EntityGraphHelper.forEntity(TestEntity.class);
        assertThrows(IllegalArgumentException.class, () -> helper.add((com.zsubera.jpa.spec.SFunction<TestEntity, ?>)null));
    }

    @Test
    void addAllWithLambdaAddsAllAndClearsLastPath() {
        EntityGraphHelper<TestEntity> helper = EntityGraphHelper.forEntity(TestEntity.class);
        helper.addAllFields(TestEntity::getParent, TestEntity::getName);
        // 批量添加后"最后路径"不明确，nestAfter 必须显式拒绝而不是静默下钻
        assertThrows(IllegalStateException.class, () -> helper.nestAfter("name"));
    }

    @Test
    void requireAssociationAcceptsAssociation() {
        EntityGraphHelper<TestEntity> helper = EntityGraphHelper.forEntity(TestEntity.class);
        assertSame(helper, helper.requireAssociation(TestEntity::getParent));
    }

    @Test
    void requireAssociationRejectsBasicAttribute() {
        EntityGraphHelper<TestEntity> helper = EntityGraphHelper.forEntity(TestEntity.class);
        assertThrows(IllegalArgumentException.class, () -> helper.requireAssociation(TestEntity::getName));
    }

    @Test
    void nestWithExplicitParentBuildsNestedPath() {
        EntityGraphHelper<TestEntity> helper = EntityGraphHelper.forEntity(TestEntity.class);
        assertSame(helper, helper.nest(TestEntity::getParent, "category"));
        assertTrue(helper.toHints(em).containsKey("javax.persistence.fetchgraph")
            || helper.toHints(em).containsKey("jakarta.persistence.fetchgraph"));
    }

    @Test
    void nestWithNonAssociationParentThrows() {
        EntityGraphHelper<TestEntity> helper = EntityGraphHelper.forEntity(TestEntity.class);
        assertThrows(IllegalArgumentException.class, () -> helper.nest(TestEntity::getName, "x"));
    }

    @Test
    void nestAfterWithoutPriorAddThrows() {
        EntityGraphHelper<TestEntity> helper = EntityGraphHelper.forEntity(TestEntity.class);
        assertThrows(IllegalStateException.class, () -> helper.nestAfter("name"));
    }

    @Test
    void nestAfterWorksAfterSingleAdd() {
        EntityGraphHelper<TestEntity> helper = EntityGraphHelper.forEntity(TestEntity.class)
            .add(TestEntity::getParent);
        // parent 上有 name 属性
        assertSame(helper, helper.nestAfter("category"));
    }

    @Test
    void addAllWithSingleStringAlsoClearsLastPath() {
        EntityGraphHelper<TestEntity> helper = EntityGraphHelper.forEntity(TestEntity.class)
            .addAll("parent");
        assertThrows(IllegalStateException.class, () -> helper.nestAfter("name"));
    }

    @Test
    void emptyAddAllThrows() {
        EntityGraphHelper<TestEntity> helper = EntityGraphHelper.forEntity(TestEntity.class);
        assertThrows(IllegalArgumentException.class, helper::addAll);
    }
}
