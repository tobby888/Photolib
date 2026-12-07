package cn.photolib.behavior;

import org.junit.jupiter.api.extension.BeforeAllCallback;
import org.junit.jupiter.api.extension.ExtensionContext;
import org.junit.jupiter.api.extension.ParameterContext;
import org.junit.jupiter.api.extension.ParameterResolver;

/**
 * 整个测试运行只启动一次被测制品，所有 {@code *BehaviorIT} 共用；JUnit 在全部测试结束时关闭它（停进程、删库）。
 */
final class PhotoLibArtifactExtension implements BeforeAllCallback, ParameterResolver {
    private static final ExtensionContext.Namespace NAMESPACE =
            ExtensionContext.Namespace.create(PhotoLibArtifactExtension.class);
    /** 启动失败只尝试一次，免得每个测试类都再等一遍启动超时。 */
    private static volatile RuntimeException startupFailure;

    @Override
    public void beforeAll(ExtensionContext context) {
        artifact(context);
    }

    @Override
    public boolean supportsParameter(ParameterContext parameter, ExtensionContext context) {
        return parameter.getParameter().getType() == PhotoLibArtifact.class;
    }

    @Override
    public Object resolveParameter(ParameterContext parameter, ExtensionContext context) {
        return artifact(context);
    }

    private static PhotoLibArtifact artifact(ExtensionContext context) {
        if (startupFailure != null) throw startupFailure;
        try {
            return context.getRoot().getStore(NAMESPACE)
                    .computeIfAbsent(PhotoLibArtifact.class, key -> PhotoLibArtifact.start(), PhotoLibArtifact.class);
        } catch (RuntimeException ex) {
            startupFailure = ex;
            throw ex;
        }
    }
}
