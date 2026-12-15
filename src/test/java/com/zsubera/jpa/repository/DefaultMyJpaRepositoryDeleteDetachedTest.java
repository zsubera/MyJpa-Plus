package com.zsubera.jpa.repository;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

import com.zsubera.jpa.autoconfigure.GlobalConfigHolder;
import jakarta.persistence.EntityManager;
import jakarta.persistence.EntityManagerFactory;
import jakarta.persistence.PersistenceUnitUtil;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.jpa.repository.support.JpaEntityInformation;

/**
 * delete(entity) 硬删除路径的分支测试：受管实体直接 remove、游离实体按 id 取回受管实例、
 * 行已不存在时幂等返回、瞬态实体拒绝。
 */
class DefaultMyJpaRepositoryDeleteDetachedTest {

    private EntityManager em;
    private PersistenceUnitUtil puu;
    private DefaultMyJpaRepository<SimpleTestEntity, Long> repo;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        JpaEntityInformation<SimpleTestEntity, Long> info = mock(JpaEntityInformation.class);
        when(info.getJavaType()).thenReturn((Class<SimpleTestEntity>)(Class<?>)SimpleTestEntity.class);
        em = mock(EntityManager.class);
        when(em.getDelegate()).thenReturn(em);
        EntityManagerFactory emf = mock(EntityManagerFactory.class);
        puu = mock(PersistenceUnitUtil.class);
        when(em.getEntityManagerFactory()).thenReturn(emf);
        when(emf.getPersistenceUnitUtil()).thenReturn(puu);
        repo = new DefaultMyJpaRepository<>(info, em);
    }

    @AfterEach
    void cleanup() {
        DefaultMyJpaRepository.clearThreadLocal();
        DefaultMyJpaRepository.setGlobalConfigProvider(null);
        GlobalConfigHolder.setConfig(null);
    }

    @Test
    void delete_managedEntity_removesDirectly() {
        SimpleTestEntity entity = new SimpleTestEntity();
        when(puu.getIdentifier(entity)).thenReturn(1L);
        when(em.contains(entity)).thenReturn(true);

        repo.delete(entity);

        verify(em).remove(entity);
        verify(em, never()).find(any(), any());
    }

    @Test
    void delete_detachedEntity_resolvesManagedInstance() {
        SimpleTestEntity entity = new SimpleTestEntity();
        SimpleTestEntity managed = new SimpleTestEntity();
        when(puu.getIdentifier(entity)).thenReturn(1L);
        when(em.contains(entity)).thenReturn(false);
        when(em.find(SimpleTestEntity.class, 1L)).thenReturn(managed);

        repo.delete(entity);

        verify(em).remove(managed);
        verify(em, never()).remove(entity);
    }

    @Test
    void delete_detachedRowAlreadyGone_isIdempotent() {
        SimpleTestEntity entity = new SimpleTestEntity();
        when(puu.getIdentifier(entity)).thenReturn(1L);
        when(em.contains(entity)).thenReturn(false);
        when(em.find(SimpleTestEntity.class, 1L)).thenReturn(null);

        assertDoesNotThrow(() -> repo.delete(entity));
        verify(em, never()).remove(any());
    }

    @Test
    void delete_transientEntity_throws() {
        SimpleTestEntity entity = new SimpleTestEntity();
        when(puu.getIdentifier(entity)).thenReturn(null);

        assertThrows(IllegalArgumentException.class, () -> repo.delete(entity));
    }

    @Test
    void delete_nullEntity_throws() {
        assertThrows(IllegalArgumentException.class, () -> repo.delete((SimpleTestEntity)null));
    }
}
