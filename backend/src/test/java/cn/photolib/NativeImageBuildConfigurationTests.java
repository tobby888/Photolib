package cn.photolib;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.sun.jna.Library;
import com.sun.jna.Structure;
import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.aot.hint.MemberCategory;
import org.springframework.aot.hint.RuntimeHints;
import org.springframework.aot.hint.RuntimeHintsRegistrar;
import org.springframework.aot.hint.predicate.RuntimeHintsPredicates;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.ImportRuntimeHints;
import org.springframework.context.annotation.Profile;
import org.springframework.context.event.EventListener;
import org.springframework.core.annotation.AnnotatedElementUtils;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.transaction.event.TransactionalEventListener;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;

import javax.xml.parsers.DocumentBuilderFactory;
import java.io.IOException;
import java.lang.annotation.Annotation;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.Parameter;
import java.net.URISyntaxException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * GraalVM Native Image 构建配置的单元测试：在普通 JVM 上、不真正跑 native-image，检查「构建出来的镜像能不能
 * 和 JAR 表现一致」所依赖的前提条件。
 *
 * <p>{@link NativeRuntimeHintsTests} 逐项守住实机验证过的具体提示；这里换一个角度，<b>按产物全量扫描</b>：
 * 扫 {@code target/classes} 里的每一个类和每一个打包资源，确认它们都被提示覆盖、没有会被 AOT 在构建期固化的条件，
 * 以及 pom 里 native 配置的关键参数还在。以后新增迁移脚本、DTO、JNA 结构体或 RuntimeHintsRegistrar 时，
 * 漏了注册会在这里直接失败，而不是等原生镜像上线后才 500。</p>
 */
class NativeImageBuildConfigurationTests {

    private static final List<Class<? extends Annotation>> AOT_FROZEN_CONDITIONS =
            List.of(ConditionalOnProperty.class, ConditionalOnExpression.class, Profile.class);

    private static Path mainClasses;
    private static List<Class<?>> applicationClasses;
    private static RuntimeHints allHints;
    private static Set<Class<?>> importedRegistrars;

    @BeforeAll
    static void scanApplicationClasses() throws Exception {
        mainClasses = classesRoot();
        ClassLoader loader = PhotoLibApplication.class.getClassLoader();
        applicationClasses = new ArrayList<>();
        try (Stream<Path> files = Files.walk(mainClasses.resolve("cn/photolib"))) {
            for (Path file : files.filter(f -> f.toString().endsWith(".class")).toList()) {
                String name = mainClasses.relativize(file).toString().replace('\\', '/')
                        .replaceAll("\\.class$", "").replace('/', '.');
                try {
                    applicationClasses.add(Class.forName(name, false, loader));
                } catch (ClassNotFoundException | LinkageError ex) {
                    throw new IllegalStateException("无法加载编译产物 " + name, ex);
                }
            }
        }
        assertThat(applicationClasses).as("target/classes 下应有项目类").hasSizeGreaterThan(100);

        // 与 Spring AOT 一样，只有被 @ImportRuntimeHints 引用的注册器才会在构建期执行。
        allHints = new RuntimeHints();
        importedRegistrars = new LinkedHashSet<>();
        for (Class<?> type : applicationClasses) {
            ImportRuntimeHints annotation = AnnotatedElementUtils.findMergedAnnotation(type, ImportRuntimeHints.class);
            if (annotation == null) continue;
            for (Class<? extends RuntimeHintsRegistrar> registrar : annotation.value()) {
                if (importedRegistrars.add(registrar)) {
                    var ctor = registrar.getDeclaredConstructor();
                    ctor.setAccessible(true);
                    ctor.newInstance().registerHints(allHints, loader);
                }
            }
        }
    }

    @Test
    void everyRuntimeHintsRegistrarIsImportedSoAotActuallyRunsIt() {
        List<Class<?>> registrars = applicationClasses.stream()
                .filter(RuntimeHintsRegistrar.class::isAssignableFrom)
                .filter(type -> !type.isInterface() && !Modifier.isAbstract(type.getModifiers()))
                .toList();

        assertThat(registrars).isNotEmpty();
        assertThat(importedRegistrars)
                .as("没有被任何 @ImportRuntimeHints 引用的 RuntimeHintsRegistrar 在原生构建时会被静默忽略")
                .containsAll(registrars);
    }

    @Test
    void everyPackagedMigrationMailTemplateAndStaticFileIsIncludedInTheImage() throws IOException {
        List<String> migrations = packagedResources("db/migration");
        assertThat(migrations).as("Flyway 迁移脚本").isNotEmpty();
        List<String> resources = new ArrayList<>(migrations);
        resources.addAll(packagedResources("mail"));
        resources.addAll(packagedResources("static"));

        for (String resource : resources) {
            assertThat(RuntimeHintsPredicates.resource().forResource(resource))
                    .as("原生镜像缺少资源 %s（JAR 里有，镜像里会读不到）", resource)
                    .accepts(allHints);
        }
    }

    @Test
    void everyApplicationTypeCanBeMaterialisedAsAJsonArrayElement() {
        int checked = 0;
        for (Class<?> type : applicationClasses) {
            // 与 PhotoLibRuntimeHints 相同：匿名类、局部类与 package-info 不会作为 JSON 元素类型出现。
            if (type.getName().matches(".*\\$\\d+.*") || type.getName().endsWith("package-info")) continue;
            assertThat(RuntimeHintsPredicates.reflection().onType(type.arrayType()))
                    .as("%s[] 未注册：Jackson 序列化 List.of/toList() 的元素数组时原生镜像会抛 MissingReflectionRegistrationError",
                            type.getName())
                    .accepts(allHints);
            checked++;
        }
        assertThat(checked).isGreaterThan(100);
    }

    @Test
    void jnaBindingsToTheImageLibraryAreReachableReflectively() {
        List<Class<?>> structures = applicationClasses.stream()
                .filter(Structure.class::isAssignableFrom)
                .filter(type -> !Modifier.isAbstract(type.getModifiers()))
                .toList();
        List<Class<?>> libraries = applicationClasses.stream()
                .filter(type -> type.isInterface() && Library.class.isAssignableFrom(type))
                .toList();

        assertThat(structures).as("JNA Structure 子类").isNotEmpty();
        assertThat(libraries).as("JNA Library 接口").isNotEmpty();
        for (Class<?> structure : structures) {
            assertThat(RuntimeHintsPredicates.reflection().onType(structure)
                    .withMemberCategories(MemberCategory.INVOKE_PUBLIC_CONSTRUCTORS, MemberCategory.ACCESS_PUBLIC_FIELDS))
                    .as("JNA 结构体 %s 需要可反射构造并读写公有字段", structure.getName())
                    .accepts(allHints);
        }
        for (Class<?> library : libraries) {
            assertThat(RuntimeHintsPredicates.proxies().forInterfaces(library))
                    .as("JNA 通过 JDK 动态代理实现 %s", library.getName())
                    .accepts(allHints);
            assertThat(RuntimeHintsPredicates.reflection().onType(library)
                    .withMemberCategory(MemberCategory.INVOKE_PUBLIC_METHODS))
                    .as("JNA 需要反射读取 %s 的方法签名", library.getName())
                    .accepts(allHints);
        }
    }

    @Test
    void noBeanUsesConditionsThatSpringAotFreezesAtBuildTime() {
        List<String> offenders = new ArrayList<>();
        for (Class<?> type : applicationClasses) {
            for (Class<? extends Annotation> condition : AOT_FROZEN_CONDITIONS) {
                if (AnnotatedElementUtils.hasAnnotation(type, condition)) {
                    offenders.add(type.getName() + " @" + condition.getSimpleName());
                }
            }
            Method[] methods;
            try {
                methods = type.getDeclaredMethods();
            } catch (LinkageError ignored) {
                continue;
            }
            for (Method method : methods) {
                if (!AnnotatedElementUtils.hasAnnotation(method, Bean.class)) continue;
                for (Class<? extends Annotation> condition : AOT_FROZEN_CONDITIONS) {
                    if (AnnotatedElementUtils.hasAnnotation(method, condition)) {
                        offenders.add(type.getName() + "#" + method.getName() + " @" + condition.getSimpleName());
                    }
                }
            }
        }
        assertThat(offenders)
                .as("这些条件在 process-aot 时按构建机的配置求值并写死，原生镜像运行时改环境变量不再生效；请改用运行时开关")
                .isEmpty();
    }

    @Test
    void everyScheduledAndEventListenerMethodIsAccessibleForSpringAot() {
        List<String> offenders = new ArrayList<>();
        for (Class<?> type : applicationClasses) {
            Method[] methods;
            try {
                methods = type.getDeclaredMethods();
            } catch (LinkageError ignored) {
                continue;
            }
            for (Method method : methods) {
                if (method.isSynthetic() || method.isBridge()) continue;
                boolean hook = AnnotatedElementUtils.hasAnnotation(method, Scheduled.class)
                        || AnnotatedElementUtils.hasAnnotation(method, EventListener.class)
                        || AnnotatedElementUtils.hasAnnotation(method, TransactionalEventListener.class);
                if (!hook) continue;
                if (Modifier.isPrivate(type.getModifiers()) || Modifier.isPrivate(method.getModifiers())) {
                    offenders.add(type.getName() + "#" + method.getName());
                }
            }
        }
        assertThat(offenders)
                .as("@Scheduled / @EventListener 方法或其所属类不应为 private，否则 Spring AOT 生成代码跨包调用可能失败")
                .isEmpty();
    }

    @Test
    void everyMyBatisMapperInterfaceIsPublicAndMultiParamCustomSqlUsesExplicitParam() {
        List<Class<?>> mappers = applicationClasses.stream()
                .filter(type -> AnnotatedElementUtils.hasAnnotation(type, Mapper.class)
                        || (type.isInterface() && BaseMapper.class.isAssignableFrom(type)))
                .toList();
        assertThat(mappers).as("@Mapper 接口").isNotEmpty();

        List<String> nonPublicMappers = new ArrayList<>();
        List<String> unnamedParams = new ArrayList<>();
        for (Class<?> mapper : mappers) {
            if (!mapper.isInterface() || !Modifier.isPublic(mapper.getModifiers())) {
                nonPublicMappers.add(mapper.getName());
            }
            for (Method method : mapper.getDeclaredMethods()) {
                if (method.isSynthetic() || method.isBridge() || method.isDefault()) continue;
                boolean hasSqlAnnotation = method.isAnnotationPresent(Select.class)
                        || method.isAnnotationPresent(Update.class)
                        || method.isAnnotationPresent(Insert.class)
                        || method.isAnnotationPresent(Delete.class);
                if (!hasSqlAnnotation || method.getParameterCount() <= 1) continue;
                for (Parameter param : method.getParameters()) {
                    if (!param.isAnnotationPresent(Param.class)) {
                        unnamedParams.add(mapper.getSimpleName() + "#" + method.getName() + "(" + param.getName() + ")");
                    }
                }
            }
        }
        assertThat(nonPublicMappers)
                .as("所有 @Mapper 接口应为 public interface，以便 MyBatis-Plus Native Image AOT 正常生成代理")
                .isEmpty();
        assertThat(unnamedParams)
                .as("多参自定义 SQL Mapper 方法应显式标注 @Param，避免原生镜像下参数名元数据缺失导致绑定失败")
                .isEmpty();
    }

    @Test
    void imageProcessingLibrariesBuiltForThisPlatformAreBundledAndOthersAreLeftOut() throws IOException {
        String platform = currentPlatform();
        assumeTrue(platform != null, "当前平台没有对应的原生图片组件");
        List<String> bundled = packagedResources("native/" + platform);
        assumeTrue(!bundled.isEmpty(), "本次构建没有生成 native/" + platform + " 组件（generate-resources 被跳过）");

        String primary = switch (platform) {
            case "windows-x86_64" -> "native/windows-x86_64/photolib-image.dll";
            case "linux-x86_64" -> "native/linux-x86_64/libphotolib-image.so";
            default -> "native/darwin-aarch64/libphotolib-image.dylib";
        };
        String vips = switch (platform) {
            case "windows-x86_64" -> "native/windows-x86_64/libvips-42.dll";
            case "linux-x86_64" -> "native/linux-x86_64/libvips-cpp.so.8.18.3";
            default -> "native/darwin-aarch64/libvips-cpp.8.18.3.dylib";
        };
        assertThat(bundled).as("NativeImageProcessor 按这两个路径流式解包并校验主库与 libvips").contains(primary, vips);
        for (String resource : bundled) {
            assertThat(RuntimeHintsPredicates.resource().forResource(resource)).accepts(allHints);
        }
        for (String other : List.of("windows-x86_64", "linux-x86_64", "darwin-aarch64")) {
            if (other.equals(platform)) continue;
            for (String resource : packagedResources("native/" + other)) {
                assertThat(RuntimeHintsPredicates.resource().forResource(resource))
                        .as("其他平台的组件 %s 不应进入本平台镜像", resource)
                        .rejects(allHints);
            }
        }
    }

    @Test
    void nativeProfileKeepsTheBuildArgumentsTheRuntimeDependsOn() throws Exception {
        Path pom = Path.of(System.getProperty("basedir", ".")).resolve("pom.xml");
        assertThat(pom).exists();
        var factory = DocumentBuilderFactory.newInstance();
        factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
        Document document = factory.newDocumentBuilder().parse(pom.toFile());
        Element nativeProfile = profile(document, "native");
        assertThat(nativeProfile).as("pom.xml 中的 native profile").isNotNull();

        Element nativePlugin = plugin(nativeProfile, "native-maven-plugin");
        assertThat(nativePlugin).as("native profile 应配置 native-maven-plugin").isNotNull();
        // CI 打包、Deplyt 部署与行为测试都按这个文件名找可执行文件。
        assertThat(text(nativePlugin, "imageName")).isEqualTo("photolib");
        assertThat(texts(nativePlugin, "buildArg")).contains(
                "--no-fallback",               // 构建失败时不能悄悄退化成需要 JVM 的 fallback 镜像
                "-march=compatibility",        // 生产机 CPU 与构建机不同
                "--enable-native-access=ALL-UNNAMED", // JNA 加载图片处理库
                "-H:+AddAllCharsets",          // GBK 等旧数据 / 导出编码
                "-H:+IncludeAllLocales",       // 中文 Locale 的日期与校验消息
                "-Djava.awt.headless=true");

        assertThat(texts(nativeProfile, "artifactId"))
                .as("MyBatis-Plus 的原生镜像支持（Mapper 代理与反射元数据）")
                .contains("mybatis-plus-spring-boot-native-image");

        Element springBootPlugin = plugin(nativeProfile, "spring-boot-maven-plugin");
        assertThat(springBootPlugin).isNotNull();
        assertThat(text(springBootPlugin, "management.endpoints.web.exposure.include"))
                .as("process-aot 需让全部 Actuator 端点生成 Bean，运行时再按配置暴露")
                .isEqualTo("*");
    }

    private static Path classesRoot() throws URISyntaxException {
        Path root = Path.of(PhotoLibApplication.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        assertThat(root).as("应从 target/classes 目录而不是 JAR 运行测试").isDirectory();
        return root;
    }

    private static List<String> packagedResources(String directory) throws IOException {
        Path dir = mainClasses.resolve(directory);
        if (!Files.isDirectory(dir)) return List.of();
        try (Stream<Path> files = Files.walk(dir)) {
            return files.filter(Files::isRegularFile)
                    .map(file -> mainClasses.relativize(file).toString().replace('\\', '/'))
                    .sorted()
                    .toList();
        }
    }

    private static String currentPlatform() {
        String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        String arch = System.getProperty("os.arch", "").toLowerCase(Locale.ROOT);
        boolean x64 = arch.equals("amd64") || arch.equals("x86_64");
        if (os.contains("win") && x64) return "windows-x86_64";
        if (os.contains("linux") && x64) return "linux-x86_64";
        if ((os.contains("mac") || os.contains("darwin")) && (arch.equals("aarch64") || arch.equals("arm64"))) {
            return "darwin-aarch64";
        }
        return null;
    }

    private static Element profile(Document document, String id) {
        NodeList profiles = document.getElementsByTagName("profile");
        for (int i = 0; i < profiles.getLength(); i++) {
            Element profile = (Element) profiles.item(i);
            if (id.equals(text(profile, "id"))) return profile;
        }
        return null;
    }

    private static Element plugin(Element scope, String artifactId) {
        NodeList plugins = scope.getElementsByTagName("plugin");
        for (int i = 0; i < plugins.getLength(); i++) {
            Element plugin = (Element) plugins.item(i);
            if (artifactId.equals(text(plugin, "artifactId"))) return plugin;
        }
        return null;
    }

    private static String text(Element scope, String tag) {
        List<String> values = texts(scope, tag);
        return values.isEmpty() ? null : values.get(0);
    }

    private static List<String> texts(Element scope, String tag) {
        List<String> values = new ArrayList<>();
        NodeList nodes = scope.getElementsByTagName(tag);
        for (int i = 0; i < nodes.getLength(); i++) {
            Node node = nodes.item(i);
            values.add(node.getTextContent().trim());
        }
        return values;
    }
}
