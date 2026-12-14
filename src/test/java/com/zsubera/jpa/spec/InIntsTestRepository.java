package com.zsubera.jpa.spec;

import com.zsubera.jpa.repository.MyJpaRepository;

/** 仅测试用：带框架默认方法的仓储，用于验证 Lambda 条件。 */
public interface InIntsTestRepository extends MyJpaRepository<TestEntity, Long> {
}
