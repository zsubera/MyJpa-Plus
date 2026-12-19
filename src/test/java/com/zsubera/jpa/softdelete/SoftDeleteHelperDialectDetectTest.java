package com.zsubera.jpa.softdelete;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import jakarta.persistence.EntityManager;
import jakarta.persistence.EntityManagerFactory;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.SQLException;
import java.util.HashMap;
import java.util.Map;
import org.hibernate.Session;
import org.hibernate.SessionFactory;
import org.hibernate.boot.spi.SessionFactoryOptions;
import org.hibernate.engine.jdbc.env.spi.JdbcEnvironment;
import org.hibernate.boot.registry.StandardServiceRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * 针对 {@link SoftDeleteHelper#detectDialect(EntityManager)} 多级降级探测链的测试：
 * 缓存 → 系统属性 → Hibernate 方言属性 → JDBC 连接元数据 → Hibernate 方言对象 → 默认值。
 */
class SoftDeleteHelperDialectDetectTest {

    @BeforeEach
    void resetCache() {
        SoftDeleteHelper.clearDialectCache();
        System.clearProperty("myjpa-plus.dialect");
    }

    @AfterEach
    void cleanup() {
        SoftDeleteHelper.clearDialectCache();
        System.clearProperty("myjpa-plus.dialect");
    }

    /** 构造带空属性表的 EntityManagerFactory mock（不命中 hibernate.dialect 属性分支）。 */
    private static EntityManagerFactory mockEmf(EntityManager em) {
        EntityManagerFactory emf = mock(EntityManagerFactory.class);
        when(emf.getProperties()).thenReturn(new HashMap<>());
        when(em.getEntityManagerFactory()).thenReturn(emf);
        return emf;
    }

    /** 让 unwrap(Connection) 与 unwrap(Session) 都抛异常，模拟事务内不可解包。 */
    private static void unwrapAlwaysThrows(EntityManager em) {
        when(em.unwrap(Connection.class)).thenThrow(new IllegalStateException("no jdbc unwrap"));
        when(em.unwrap(Session.class)).thenThrow(new IllegalStateException("no session unwrap"));
    }

    private static Connection mockConnection(String productName, String url) throws Exception {
        Connection conn = mock(Connection.class);
        DatabaseMetaData md = mock(DatabaseMetaData.class);
        when(conn.getMetaData()).thenReturn(md);
        when(md.getDatabaseProductName()).thenReturn(productName);
        when(md.getURL()).thenReturn(url);
        return conn;
    }

    // ---- 系统属性 ----

    @Test
    void systemProperty_overridesDetection() {
        System.setProperty("myjpa-plus.dialect", "MySQL");
        EntityManager em = mock(EntityManager.class);
        assertEquals("mysql", SoftDeleteHelper.detectDialect(em));
        verifyNoInteractions(em);
    }

    // ---- hibernate.dialect 属性分支 ----

    @Test
    void hibernateDialectProperty_mysql() {
        EntityManager em = mock(EntityManager.class);
        EntityManagerFactory emf = mockEmf(em);
        when(emf.getProperties())
            .thenReturn(Map.<String, Object>of("hibernate.dialect", "org.hibernate.dialect.MySQLDialect"));
        assertEquals("mysql", SoftDeleteHelper.detectDialect(em));
    }

    @Test
    void hibernateDialectProperty_postgresql() {
        EntityManager em = mock(EntityManager.class);
        EntityManagerFactory emf = mockEmf(em);
        when(emf.getProperties())
            .thenReturn(Map.<String, Object>of("hibernate.dialect", "org.hibernate.dialect.PostgreSQLDialect"));
        assertEquals("postgresql", SoftDeleteHelper.detectDialect(em));
    }

    @Test
    void hibernateDialectProperty_oracle() {
        EntityManager em = mock(EntityManager.class);
        EntityManagerFactory emf = mockEmf(em);
        when(emf.getProperties())
            .thenReturn(Map.<String, Object>of("hibernate.dialect", "org.hibernate.dialect.OracleDialect"));
        assertEquals("oracle", SoftDeleteHelper.detectDialect(em));
    }

    @Test
    void hibernateDialectProperty_sqlserver() {
        EntityManager em = mock(EntityManager.class);
        EntityManagerFactory emf = mockEmf(em);
        when(emf.getProperties())
            .thenReturn(Map.<String, Object>of("hibernate.dialect", "org.hibernate.dialect.SQLServerDialect"));
        assertEquals("sqlserver", SoftDeleteHelper.detectDialect(em));
    }

    @Test
    void hibernateDialectProperty_microsoftKeyword() {
        EntityManager em = mock(EntityManager.class);
        EntityManagerFactory emf = mockEmf(em);
        when(emf.getProperties())
            .thenReturn(Map.<String, Object>of("hibernate.dialect", "com.microsoft.something.CustomDialect"));
        assertEquals("sqlserver", SoftDeleteHelper.detectDialect(em));
    }

    @Test
    void hibernateDialectProperty_unknown_fallsThroughToDefault() throws Exception {
        EntityManager em = mock(EntityManager.class);
        mockEmf(em);
        unwrapAlwaysThrows(em);
        assertEquals("postgresql", SoftDeleteHelper.detectDialect(em));
        // 结果按 EMF 缓存：第二次调用不再触碰 EM
        assertEquals("postgresql", SoftDeleteHelper.detectDialect(em));
        verify(em, times(1)).unwrap(Connection.class);
    }

    // ---- JDBC 连接元数据分支（detectFromConnection）----

    @Test
    void connectionProductName_mysql() throws Exception {
        EntityManager em = mock(EntityManager.class);
        mockEmf(em);
        Connection conn = mockConnection("MySQL", "jdbc:mysql://localhost/db");
        when(em.unwrap(Connection.class)).thenReturn(conn);
        assertEquals("mysql", SoftDeleteHelper.detectDialect(em));
    }

    @Test
    void connectionProductName_mariadb() throws Exception {
        EntityManager em = mock(EntityManager.class);
        mockEmf(em);
        Connection conn = mockConnection("MariaDB", null);
        when(em.unwrap(Connection.class)).thenReturn(conn);
        assertEquals("mysql", SoftDeleteHelper.detectDialect(em));
    }

    @Test
    void connectionUrlPrefix_mysql() throws Exception {
        EntityManager em = mock(EntityManager.class);
        mockEmf(em);
        Connection conn = mockConnection("Some Unknown DB", "jdbc:mysql://localhost/db");
        when(em.unwrap(Connection.class)).thenReturn(conn);
        assertEquals("mysql", SoftDeleteHelper.detectDialect(em));
    }

    @Test
    void connectionProductName_postgresql() throws Exception {
        EntityManager em = mock(EntityManager.class);
        mockEmf(em);
        Connection conn = mockConnection("PostgreSQL", "jdbc:postgresql://localhost/db");
        when(em.unwrap(Connection.class)).thenReturn(conn);
        assertEquals("postgresql", SoftDeleteHelper.detectDialect(em));
    }

    @Test
    void connectionProductName_oracle() throws Exception {
        EntityManager em = mock(EntityManager.class);
        mockEmf(em);
        Connection conn = mockConnection("Oracle", "jdbc:oracle:thin:@localhost:1521");
        when(em.unwrap(Connection.class)).thenReturn(conn);
        assertEquals("oracle", SoftDeleteHelper.detectDialect(em));
    }

    @Test
    void connectionProductName_sqlserver() throws Exception {
        EntityManager em = mock(EntityManager.class);
        mockEmf(em);
        Connection conn = mockConnection("Microsoft SQL Server", "jdbc:sqlserver://localhost");
        when(em.unwrap(Connection.class)).thenReturn(conn);
        assertEquals("sqlserver", SoftDeleteHelper.detectDialect(em));
    }

    @Test
    void connectionProductName_h2() throws Exception {
        EntityManager em = mock(EntityManager.class);
        mockEmf(em);
        Connection conn = mockConnection("H2", "jdbc:h2:mem:test");
        when(em.unwrap(Connection.class)).thenReturn(conn);
        assertEquals("h2", SoftDeleteHelper.detectDialect(em));
    }

    @Test
    void connectionProductName_sqlite() throws Exception {
        EntityManager em = mock(EntityManager.class);
        mockEmf(em);
        Connection conn = mockConnection("SQLite", "jdbc:sqlite::memory:");
        when(em.unwrap(Connection.class)).thenReturn(conn);
        assertEquals("sqlite", SoftDeleteHelper.detectDialect(em));
    }

    @Test
    void connectionUnknownProduct_fallsToDialectObject_thenDefault() throws Exception {
        EntityManager em = mock(EntityManager.class);
        mockEmf(em);
        Connection conn = mockConnection("Daffodil DB", "jdbc:daffodil://localhost");
        when(em.unwrap(Connection.class)).thenReturn(conn);
        assertEquals("postgresql", SoftDeleteHelper.detectDialect(em));
    }

    @Test
    void connectionMetadataThrows_fallsToDefault() throws Exception {
        EntityManager em = mock(EntityManager.class);
        mockEmf(em);
        Connection conn = mock(Connection.class);
        when(conn.getMetaData()).thenThrow(new SQLException("boom"));
        when(em.unwrap(Connection.class)).thenReturn(conn);
        assertEquals("postgresql", SoftDeleteHelper.detectDialect(em));
    }

    // ---- Hibernate Session 降级（connectionViaHibernate）----

    @Test
    void hibernateSessionFallback_doWorkOnly_returnsDefault() throws Exception {
        EntityManager em = mock(EntityManager.class);
        mockEmf(em);
        when(em.unwrap(Connection.class)).thenThrow(new IllegalStateException("no jdbc unwrap"));
        Session session = mock(Session.class);
        when(em.unwrap(Session.class)).thenReturn(session);
        assertEquals("postgresql", SoftDeleteHelper.detectDialect(em));
        // doWork 被调用过（用于调试日志），但不产出连接
        verify(session).doWork(any());
    }

    @Test
    void hibernateSessionFallback_alsoThrows_returnsDefault() {
        EntityManager em = mock(EntityManager.class);
        mockEmf(em);
        unwrapAlwaysThrows(em);
        assertEquals("postgresql", SoftDeleteHelper.detectDialect(em));
    }

    // ---- Hibernate 方言对象分支（detectFromDialectObject）----

    /** 构造 SessionFactory 链式 mock，使 detectFromDialectObject 能取到方言对象。 */
    private void stubDialectObject(EntityManager em, Object dialect) {
        SessionFactory sf = mock(SessionFactory.class);
        when(sf.getProperties()).thenReturn(new HashMap<>());
        when(em.getEntityManagerFactory()).thenReturn(sf);
        SessionFactoryOptions opts = mock(SessionFactoryOptions.class);
        StandardServiceRegistry reg = mock(StandardServiceRegistry.class);
        JdbcEnvironment env = mock(JdbcEnvironment.class);
        when(sf.getSessionFactoryOptions()).thenReturn(opts);
        when(opts.getServiceRegistry()).thenReturn(reg);
        when(reg.getService(JdbcEnvironment.class)).thenReturn(env);
        when(env.getDialect()).thenReturn((org.hibernate.dialect.Dialect)dialect);
    }

    @Test
    void dialectObject_mysql() {
        EntityManager em = mock(EntityManager.class);
        stubDialectObject(em, new org.hibernate.dialect.MySQLDialect());
        unwrapAlwaysThrows(em);
        assertEquals("mysql", SoftDeleteHelper.detectDialect(em));
    }

    @Test
    void dialectObject_postgresql() {
        EntityManager em = mock(EntityManager.class);
        stubDialectObject(em, new org.hibernate.dialect.PostgreSQLDialect());
        unwrapAlwaysThrows(em);
        assertEquals("postgresql", SoftDeleteHelper.detectDialect(em));
    }

    @Test
    void dialectObject_oracle() {
        EntityManager em = mock(EntityManager.class);
        stubDialectObject(em, new org.hibernate.dialect.OracleDialect());
        unwrapAlwaysThrows(em);
        assertEquals("oracle", SoftDeleteHelper.detectDialect(em));
    }

    @Test
    void dialectObject_sqlserver() {
        EntityManager em = mock(EntityManager.class);
        stubDialectObject(em, new org.hibernate.dialect.SQLServerDialect());
        unwrapAlwaysThrows(em);
        assertEquals("sqlserver", SoftDeleteHelper.detectDialect(em));
    }

    @Test
    void dialectObject_h2() {
        EntityManager em = mock(EntityManager.class);
        stubDialectObject(em, new org.hibernate.dialect.H2Dialect());
        unwrapAlwaysThrows(em);
        assertEquals("h2", SoftDeleteHelper.detectDialect(em));
    }

    @Test
    void dialectObject_nullService_returnsDefault() {
        EntityManager em = mock(EntityManager.class);
        SessionFactory sf = mock(SessionFactory.class);
        when(sf.getProperties()).thenReturn(new HashMap<>());
        when(em.getEntityManagerFactory()).thenReturn(sf);
        SessionFactoryOptions opts = mock(SessionFactoryOptions.class);
        StandardServiceRegistry reg = mock(StandardServiceRegistry.class);
        when(sf.getSessionFactoryOptions()).thenReturn(opts);
        when(opts.getServiceRegistry()).thenReturn(reg);
        when(reg.getService(JdbcEnvironment.class)).thenReturn(null);
        unwrapAlwaysThrows(em);
        assertEquals("postgresql", SoftDeleteHelper.detectDialect(em));
    }

    @Test
    void dialectObject_throws_returnsDefault() {
        EntityManager em = mock(EntityManager.class);
        SessionFactory sf = mock(SessionFactory.class);
        when(sf.getProperties()).thenReturn(new HashMap<>());
        when(em.getEntityManagerFactory()).thenReturn(sf);
        when(sf.getSessionFactoryOptions()).thenThrow(new IllegalStateException("boom"));
        unwrapAlwaysThrows(em);
        assertEquals("postgresql", SoftDeleteHelper.detectDialect(em));
    }

    // ---- 外层异常与缓存行为 ----

    @Test
    void factoryThrows_returnsDefaultButDoesNotCache() throws Exception {
        EntityManager em = mock(EntityManager.class);
        when(em.getEntityManagerFactory()).thenThrow(new IllegalStateException("emf not ready"));
        assertEquals("postgresql", SoftDeleteHelper.detectDialect(em));

        // 瞬态失败未被缓存：EMF 就绪后同一 em 能重新探测出正确方言
        EntityManagerFactory emf = mock(EntityManagerFactory.class);
        when(emf.getProperties()).thenReturn(new HashMap<>());
        doReturn(emf).when(em).getEntityManagerFactory();
        Connection conn = mockConnection("MySQL", "jdbc:mysql://localhost/db");
        when(em.unwrap(Connection.class)).thenReturn(conn);
        assertEquals("mysql", SoftDeleteHelper.detectDialect(em));
    }

    @Test
    void detectionResult_isCached() throws Exception {
        EntityManager em = mock(EntityManager.class);
        mockEmf(em);
        Connection conn = mockConnection("MySQL", "jdbc:mysql://localhost/db");
        when(em.unwrap(Connection.class)).thenReturn(conn);
        assertEquals("mysql", SoftDeleteHelper.detectDialect(em));
        // 第二次命中缓存，不再触碰 EM
        assertEquals("mysql", SoftDeleteHelper.detectDialect(em));
        verify(em, times(1)).unwrap(Connection.class);
    }

    // ---- 多数据源隔离（按 EntityManagerFactory 缓存）----

    @Test
    void twoEntityManagers_resolveIndependentDialects() throws Exception {
        EntityManager emMySql = mock(EntityManager.class);
        mockEmf(emMySql);
        Connection connMy = mockConnection("MySQL", "jdbc:mysql://localhost/db");
        when(emMySql.unwrap(Connection.class)).thenReturn(connMy);

        EntityManager emOracle = mock(EntityManager.class);
        mockEmf(emOracle);
        Connection connOra = mockConnection("Oracle", "jdbc:oracle:thin:@localhost:1521");
        when(emOracle.unwrap(Connection.class)).thenReturn(connOra);

        assertEquals("mysql", SoftDeleteHelper.detectDialect(emMySql));
        assertEquals("oracle", SoftDeleteHelper.detectDialect(emOracle));
        // 交叉再取一次：各自命中自己的缓存，不会互相污染
        assertEquals("mysql", SoftDeleteHelper.detectDialect(emMySql));
        assertEquals("oracle", SoftDeleteHelper.detectDialect(emOracle));
        verify(emMySql, times(1)).unwrap(Connection.class);
        verify(emOracle, times(1)).unwrap(Connection.class);
    }

    @Test
    void nullEntityManagerFactory_fallsBackToProbeWithoutCache() throws Exception {
        EntityManager em = mock(EntityManager.class); // getEntityManagerFactory() 返回 null
        Connection conn = mockConnection("PostgreSQL", "jdbc:postgresql://localhost/db");
        when(em.unwrap(Connection.class)).thenReturn(conn);

        assertEquals("postgresql", SoftDeleteHelper.detectDialect(em));
        assertEquals("postgresql", SoftDeleteHelper.detectDialect(em));
        // 无 EMF 无法按数据源隔离缓存：每次都重新探测
        verify(em, times(2)).unwrap(Connection.class);
    }
}
