package cn.photolib;

import cn.photolib.photo.PhotoTechnicalInfo;
import com.aliyuncs.AcsError;
import com.aliyuncs.dm.model.v20151123.SingleSendMailResponse;
import com.aliyuncs.eci.model.v20180808.CreateContainerGroupResponse;
import com.aliyuncs.eci.model.v20180808.DeleteContainerGroupResponse;
import com.aliyuncs.eci.model.v20180808.DescribeContainerGroupsResponse;
import com.aliyuncs.http.clients.ApacheHttpClient;
import com.aliyuncs.http.clients.CompatibleUrlConnClient;
import org.openxmlformats.schemas.drawingml.x2006.picture.CTPicture;
import org.springframework.aot.hint.BindingReflectionHintsRegistrar;
import org.springframework.aot.hint.MemberCategory;
import org.springframework.aot.hint.RuntimeHints;
import org.springframework.aot.hint.RuntimeHintsRegistrar;
import org.springframework.aot.hint.TypeReference;
import org.springframework.core.io.Resource;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;
import org.springframework.util.ClassUtils;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.List;

final class PhotoLibRuntimeHints implements RuntimeHintsRegistrar {
    private static final List<String> POI_SCHEMA_PACKAGES = List.of(
            "org/openxmlformats/schemas/spreadsheetml/x2006",
            "org/openxmlformats/schemas/wordprocessingml/x2006",
            "org/openxmlformats/schemas/drawingml/x2006",
            "org/openxmlformats/schemas/officeDocument/x2006",
            "org/openxmlformats/schemas/xpackage/x2006"
    );

    private static final List<String> XMLBEANS_TYPE_SYSTEM_HOLDERS = List.of(
            "org.apache.poi.schemas.ooxml.system.ooxml.TypeSystemHolder",
            "org.apache.xmlbeans.metadata.system.sXMLCONFIG.TypeSystemHolder",
            "org.apache.xmlbeans.metadata.system.sXMLLANG.TypeSystemHolder",
            "org.apache.xmlbeans.metadata.system.sXMLSCHEMA.TypeSystemHolder",
            "org.apache.xmlbeans.metadata.system.sXMLTOOLS.TypeSystemHolder"
    );

    @Override
    public void registerHints(RuntimeHints hints, ClassLoader classLoader) {
        hints.resources()
                .registerPattern("static/**")
                .registerPattern("db/migration/**")
                .registerPattern("mail/**");

        registerPoiAndXmlBeansHints(hints, classLoader);
        registerAliyunSdkHints(hints);
        registerMailHints(hints);
        registerFlywayHints(hints);
        registerCaffeineHints(hints, classLoader);
        registerJsonArrayTypes(hints, classLoader);
        new BindingReflectionHintsRegistrar().registerReflectionHints(hints.reflection(), PhotoTechnicalInfo.class);
        // metadata-extractor 通过 DirectoryTiffHandler.pushDirectory 反射构造各厂商的 EXIF 目录。
        registerClassPattern(hints, new PathMatchingResourcePatternResolver(classLoader),
                "classpath*:com/drew/metadata/exif/**/*Directory.class", MemberCategory.INVOKE_PUBLIC_CONSTRUCTORS);
    }

    /**
     * Apache POI (XSSFWorkbook / XWPFDocument) 依赖 XMLBeans 在运行时通过反射加载 schema 类型与 .xsb 元数据。
     */
    private static void registerPoiAndXmlBeansHints(RuntimeHints hints, ClassLoader classLoader) {
        hints.resources()
                .registerPattern("org/apache/poi/schemas/ooxml/system/ooxml/**")
                .registerPattern("org/apache/xmlbeans/metadata/system/**")
                .registerResourceBundle("org.apache.xmlbeans.impl.regex.message");

        for (String holder : XMLBEANS_TYPE_SYSTEM_HOLDERS) {
            hints.reflection().registerType(TypeReference.of(holder),
                    MemberCategory.ACCESS_PUBLIC_FIELDS,
                    MemberCategory.ACCESS_DECLARED_FIELDS);
        }
        // XWPFRun.addPicture -> XmlObjectBase._typedArray 通过反射实例化 CTPicture[] 数组。
        hints.reflection().registerType(CTPicture[].class);

        PathMatchingResourcePatternResolver resolver = new PathMatchingResourcePatternResolver(classLoader);
        for (String pkg : POI_SCHEMA_PACKAGES) {
            registerClassPattern(hints, resolver, "classpath*:" + pkg + "/**/impl/*Impl.class",
                    MemberCategory.INVOKE_PUBLIC_CONSTRUCTORS);
            registerClassPattern(hints, resolver, "classpath*:" + pkg + "/**/*$Enum.class",
                    MemberCategory.ACCESS_PUBLIC_FIELDS,
                    MemberCategory.ACCESS_DECLARED_FIELDS);
        }
    }

    private static void registerClassPattern(RuntimeHints hints, PathMatchingResourcePatternResolver resolver,
                                             String pattern, MemberCategory... categories) {
        try {
            String packagePrefix = pattern.substring("classpath*:".length(), pattern.indexOf("/**") + 1);
            for (Resource resource : resolver.getResources(pattern)) {
                String url = resource.getURL().toString();
                int marker = url.lastIndexOf(packagePrefix);
                if (marker < 0 || !url.endsWith(".class")) continue;
                String className = url.substring(marker, url.length() - ".class".length()).replace('/', '.');
                hints.reflection().registerType(TypeReference.of(className), categories);
            }
        } catch (IOException ex) {
            throw new UncheckedIOException("扫描反射注册类失败: " + pattern, ex);
        }
    }

    /**
     * 阿里云 OSS SDK 初始化时会读取 ResourceBundle（oss / common）和 properties 资源；
     * DirectMail 客户端则依赖 endpoints.json / regions.txt 以及反射反序列化响应类型。
     */
    private static void registerAliyunSdkHints(RuntimeHints hints) {
        hints.resources()
                .registerResourceBundle("oss")
                .registerResourceBundle("common")
                .registerPattern("versioninfo.properties")
                .registerPattern("oss.mime.types")
                .registerPattern("endpoints.json")
                .registerPattern("project.properties")
                .registerPattern("regions.txt");

        for (Class<?> response : List.of(SingleSendMailResponse.class, CreateContainerGroupResponse.class,
                DeleteContainerGroupResponse.class, DescribeContainerGroupsResponse.class)) {
            hints.reflection().registerType(response,
                    MemberCategory.INVOKE_PUBLIC_CONSTRUCTORS,
                    MemberCategory.INVOKE_PUBLIC_METHODS,
                    MemberCategory.ACCESS_DECLARED_FIELDS);
        }
        // DefaultAcsClient 解析非 2xx 错误响应时通过 AcsError.class.newInstance() 与 Gson 反射构造错误对象；
        // HttpClientFactory.buildClient() 则通过 Class.forName + 反射构造 HTTP 客户端实现。
        hints.reflection().registerType(AcsError.class,
                MemberCategory.INVOKE_PUBLIC_CONSTRUCTORS,
                MemberCategory.INVOKE_PUBLIC_METHODS,
                MemberCategory.ACCESS_DECLARED_FIELDS);
        hints.reflection().registerType(ApacheHttpClient.class,
                MemberCategory.INVOKE_PUBLIC_CONSTRUCTORS,
                MemberCategory.INVOKE_PUBLIC_METHODS);
        hints.reflection().registerType(CompatibleUrlConnClient.class,
                MemberCategory.INVOKE_PUBLIC_CONSTRUCTORS,
                MemberCategory.INVOKE_PUBLIC_METHODS);
    }

    /**
     * Jakarta Mail / Angus Mail 通过 ServiceLoader、META-INF/mailcap 与 Class.forName 动态加载
     * SMTP 传输实现、MIME 内容处理器、StreamProvider 与 SASL 认证器。
     * 显式补齐资源和反射提示，确保原生镜像里动态新建多组 SMTP 连接（SSL / STARTTLS / 明文、内嵌图片）与 JVM 一致。
     */
    private static void registerMailHints(RuntimeHints hints) {
        hints.resources()
                .registerPattern("META-INF/services/jakarta.mail.*")
                .registerPattern("META-INF/services/jakarta.mail.util.*")
                .registerPattern("META-INF/services/jakarta.activation.spi.*")
                .registerPattern("META-INF/mailcap")
                .registerPattern("META-INF/mailcap.default")
                .registerPattern("META-INF/jakarta.mailcap")
                .registerPattern("META-INF/jakarta.mailcap.default")
                .registerPattern("META-INF/mime.types")
                .registerPattern("META-INF/mimetypes.default")
                .registerPattern("META-INF/jakarta.mime.types")
                .registerPattern("META-INF/jakarta.mimetypes.default")
                .registerPattern("META-INF/javamail.providers")
                .registerPattern("META-INF/javamail.default.providers")
                .registerPattern("META-INF/jakarta.providers")
                .registerPattern("META-INF/jakarta.default.providers")
                .registerPattern("META-INF/javamail.address.map")
                .registerPattern("META-INF/javamail.default.address.map")
                .registerPattern("META-INF/jakarta.address.map")
                .registerPattern("META-INF/jakarta.default.address.map")
                .registerPattern("META-INF/javamail.charset.map")
                .registerPattern("META-INF/jakarta.charset.map");

        for (String typeName : List.of(
                "org.eclipse.angus.mail.smtp.SMTPProvider",
                "org.eclipse.angus.mail.smtp.SMTPSSLProvider",
                "org.eclipse.angus.mail.smtp.SMTPTransport",
                "org.eclipse.angus.mail.smtp.SMTPSSLTransport",
                "org.eclipse.angus.mail.smtp.SMTPSaslAuthenticator",
                "org.eclipse.angus.mail.util.MailStreamProvider",
                "org.eclipse.angus.activation.MailcapRegistryProviderImpl",
                "org.eclipse.angus.activation.MimeTypeRegistryProviderImpl",
                "org.eclipse.angus.mail.handlers.text_plain",
                "org.eclipse.angus.mail.handlers.text_html",
                "org.eclipse.angus.mail.handlers.text_xml",
                "org.eclipse.angus.mail.handlers.multipart_mixed",
                "org.eclipse.angus.mail.handlers.message_rfc822")) {
            hints.reflection().registerType(TypeReference.of(typeName),
                    MemberCategory.INVOKE_PUBLIC_CONSTRUCTORS,
                    MemberCategory.INVOKE_PUBLIC_METHODS);
        }
    }

    /**
     * GraalVM 官方可达性元数据仓库仅内置 flyway-core / postgresql / sqlserver，不含 flyway-mysql；
     * 显式注册 MySQL / MariaDB DatabaseType 插件及其 ServiceLoader 声明，防止原生镜像启动迁移时丢失驱动插件。
     */
    private static void registerFlywayHints(RuntimeHints hints) {
        hints.resources().registerPattern("META-INF/services/org.flywaydb.core.extensibility.Plugin");
        hints.reflection().registerType(TypeReference.of("org.flywaydb.database.mysql.MySQLDatabaseType"),
                MemberCategory.INVOKE_PUBLIC_CONSTRUCTORS);
        hints.reflection().registerType(TypeReference.of("org.flywaydb.database.mysql.mariadb.MariaDBDatabaseType"),
                MemberCategory.INVOKE_PUBLIC_CONSTRUCTORS);
    }

    /**
     * Caffeine 3.x 通过 {@code LocalCacheFactory} 与 {@code NodeFactory} 按配置组合（容量、过期策略、
     * 统计、引用类型等）拼出全大写缩写类名（如 {@code SSMSW}、{@code PSWMS}）并在运行时反射构造。
     * 显式扫描并注册这些代码生成类，保证 GraalVM Native Image 下任意缓存配置都能正常实例化。
     */
    private static void registerCaffeineHints(RuntimeHints hints, ClassLoader classLoader) {
        PathMatchingResourcePatternResolver resolver = new PathMatchingResourcePatternResolver(classLoader);
        String prefix = "com/github/benmanes/caffeine/cache/";
        try {
            for (Resource resource : resolver.getResources("classpath*:" + prefix + "*.class")) {
                String url = resource.getURL().toString();
                int marker = url.lastIndexOf(prefix);
                if (marker < 0 || !url.endsWith(".class")) continue;
                String simple = url.substring(marker + prefix.length(), url.length() - ".class".length());
                // Caffeine 的 BoundedLocalCache 与 Node 代码生成子类均为全大写字母缩写（2~12 位）。
                if (!simple.matches("^[A-Z]{2,12}$")) continue;
                hints.reflection().registerType(
                        TypeReference.of("com.github.benmanes.caffeine.cache." + simple),
                        MemberCategory.INVOKE_PUBLIC_CONSTRUCTORS,
                        MemberCategory.INVOKE_DECLARED_CONSTRUCTORS,
                        MemberCategory.ACCESS_DECLARED_FIELDS);
            }
        } catch (IOException ex) {
            throw new UncheckedIOException("扫描 Caffeine 生成类失败", ex);
        }
    }

    /**
     * Jackson 序列化 {@code List.of(...)} / {@code Stream.toList()} 得到的不可变列表时，会把
     * {@code ImmutableCollections.ListN} 当作 Bean 内省它的构造器 {@code ListN(E[], boolean)}，
     * 按元素类型解析出 {@code E[]} 并反射创建这个数组类型。JVM 上这无需声明；原生镜像里没注册的
     * 数组类型直接抛 MissingReflectionRegistrationError（例如 {@code ProjectFormula[]}），接口返回 500。
     *
     * <p>Spring AOT 只为接口返回类型注册元素类型本身，不注册它们的数组类型；这里在构建期扫描本项目的
     * 全部类，连同常见的 JDK 值类型一起注册数组类型。只登记类型、不开放成员，镜像体积几乎不变，
     * 以后新增的 DTO 也自动覆盖。</p>
     */
    private static void registerJsonArrayTypes(RuntimeHints hints, ClassLoader classLoader) {
        for (Class<?> type : List.of(Object.class, String.class, Boolean.class, Integer.class, Long.class,
                Double.class, java.math.BigDecimal.class, java.time.LocalDate.class,
                java.time.LocalDateTime.class, java.time.LocalTime.class, java.time.Instant.class,
                java.time.OffsetDateTime.class, java.util.UUID.class, java.util.Map.class,
                java.util.List.class, java.util.Set.class)) {
            hints.reflection().registerType(type.arrayType());
        }

        PathMatchingResourcePatternResolver resolver = new PathMatchingResourcePatternResolver(classLoader);
        String root = PhotoLibRuntimeHints.class.getPackageName().replace('.', '/') + "/";
        try {
            for (Resource resource : resolver.getResources("classpath*:" + root + "**/*.class")) {
                String url = resource.getURL().toString();
                int marker = url.lastIndexOf(root);
                if (marker < 0) continue;
                String className = url.substring(marker, url.length() - ".class".length()).replace('/', '.');
                // 匿名类（Foo$1）不会作为 JSON 元素类型出现。
                if (className.matches(".*\\$\\d+.*") || className.endsWith("package-info")) continue;
                Class<?> type;
                try {
                    type = ClassUtils.forName(className, classLoader);
                } catch (ClassNotFoundException | LinkageError ignored) {
                    continue;
                }
                hints.reflection().registerType(type.arrayType());
            }
        } catch (IOException ex) {
            throw new UncheckedIOException("扫描项目类失败: " + root, ex);
        }
    }
}
