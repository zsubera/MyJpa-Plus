package com.zsubera.jpa.spec;

import static org.junit.jupiter.api.Assertions.*;

import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;

/**
 * {@link ConditionBuilder#inInts} / {@link ConditionBuilder#notInInts} 测试（1.3.12 新增）。
 * 为整型 IN 提供不受 varargs/Collection 重载推断影响的明确入口。
 */
@DataJpaTest
@org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase(
    replace = org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase.Replace.NONE)
@org.springframework.test.context.ContextConfiguration(classes = TestApplication.class)
class ConditionBuilderInIntsTest {

    @Autowired
    private InIntsTestRepository repository;

    @BeforeEach
    void setUp() {
        repository.deleteAll();
        repository.saveAll(List.of(entity("a", 0), entity("b", 1), entity("c", 2)));
    }

    private static TestEntity entity(String name, int status) {
        TestEntity e = new TestEntity();
        e.setName(name);
        e.setStatus(status);
        return e;
    }

    @Test
    void inIntsMatchesMultipleValues() {
        List<TestEntity> found = repository.findAll(s -> s.inInts(TestEntity::getStatus, 0, 1));
        assertEquals(2, found.size());
    }

    @Test
    void inIntsWithSingleValueMatches() {
        List<TestEntity> found = repository.findAll(s -> s.inInts(TestEntity::getStatus, 2));
        assertEquals(1, found.size());
        assertEquals("c", found.get(0).getName());
    }

    @Test
    void notInIntsExcludesValues() {
        List<TestEntity> found = repository.findAll(s -> s.notInInts(TestEntity::getStatus, 0, 1));
        assertEquals(1, found.size());
        assertEquals("c", found.get(0).getName());
    }

    @Test
    void inIntsWithoutValuesThrows() {
        // Spring 会把参数校验异常包装成 InvalidDataAccessApiUsageException
        RuntimeException ex = assertThrows(RuntimeException.class,
            () -> repository.findAll(s -> s.inInts(TestEntity::getStatus)));
        assertTrue(hasIllegalArgumentCause(ex), "应包含 IllegalArgumentException 原因: " + ex);
    }

    @Test
    void inIntsNullFieldThrows() {
        RuntimeException ex = assertThrows(RuntimeException.class,
            () -> repository.findAll(s -> s.inInts(null, 1, 2)));
        assertTrue(hasIllegalArgumentCause(ex), "应包含 IllegalArgumentException 原因: " + ex);
    }

    private static boolean hasIllegalArgumentCause(Throwable t) {
        for (Throwable cur = t; cur != null; cur = cur.getCause()) {
            if (cur instanceof IllegalArgumentException) {
                return true;
            }
        }
        return false;
    }
}
