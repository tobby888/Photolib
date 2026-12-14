package cn.photolib;

import cn.photolib.common.cache.AppCacheRegistry;
import org.springframework.context.ApplicationContext;
import org.springframework.core.Ordered;
import org.springframework.test.context.TestContext;
import org.springframework.test.context.support.AbstractTestExecutionListener;

/**
 * 保证共享 Spring 上下文的集成测试彼此隔离：每次测试方法开始前、{@code @BeforeEach} 夹具写库后、
 * 以及事务回滚完成后自动清空全站进程内 Caffeine 缓存，避免上一用例经裸 SQL 写入并回滚的夹具污染下一用例。
 */
public class TestCacheResetListener extends AbstractTestExecutionListener {

    @Override
    public int getOrder() {
        // HIGHEST_PRECEDENCE：beforeTestMethod 最先跑，afterTestMethod 最后跑（位于事务回滚之后）。
        return Ordered.HIGHEST_PRECEDENCE;
    }

    @Override
    public void beforeTestMethod(TestContext testContext) {
        clearCaches(testContext);
    }

    @Override
    public void beforeTestExecution(TestContext testContext) {
        clearCaches(testContext);
    }

    @Override
    public void afterTestMethod(TestContext testContext) {
        clearCaches(testContext);
    }

    private static void clearCaches(TestContext testContext) {
        if (!testContext.hasApplicationContext()) {
            return;
        }
        ApplicationContext context = testContext.getApplicationContext();
        context.getBeanProvider(AppCacheRegistry.class).ifAvailable(AppCacheRegistry::invalidateAll);
    }
}
