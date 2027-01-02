package cn.photolib.behavior;

import com.sun.net.httpserver.HttpServer;
import tools.jackson.databind.JsonNode;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 被测制品：把打包好的 JAR（{@code java -jar}）或 GraalVM 原生可执行文件当成黑盒进程启动，
 * 连一个专用的空 MySQL 库、用本地磁盘存储，跑完整个测试套件后停掉进程并删库。
 *
 * <p>两种制品用同一套环境变量、同一组测试断言，因此「JAR 能过、镜像不能过」就是原生镜像的行为差异。</p>
 *
 * <p>配置（系统属性，或同名大写下划线环境变量，例如 {@code PHOTOLIB_IT_DB_URL}）：</p>
 * <ul>
 *   <li>{@code photolib.it.target}：{@code jar}（默认）或 {@code native}</li>
 *   <li>{@code photolib.it.artifact}：制品路径；默认在 {@code photolib.it.buildDirectory}（默认 target）里找</li>
 *   <li>{@code photolib.it.db.url}：MySQL 服务器地址，不带库名，默认 {@code jdbc:mysql://127.0.0.1:3306}</li>
 *   <li>{@code photolib.it.db.username} / {@code photolib.it.db.password}：需要建库删库权限，默认 root / 空</li>
 *   <li>{@code photolib.it.startupTimeoutSeconds}：等待健康检查的上限，默认 300</li>
 *   <li>{@code photolib.it.keepDatabase}：{@code true} 时测试结束不删库，便于排查</li>
 * </ul>
 */
final class PhotoLibArtifact implements AutoCloseable {
    enum Kind { JAR, NATIVE }

    static final String ADMIN_USERNAME = "it_admin";
    static final String ADMIN_INITIAL_PASSWORD = "ItInit-2026!Qx";
    static final String ADMIN_PASSWORD = "ItAdminNew-2026!Qx";
    /** 运行时才决定暴露哪些 Actuator 端点；原生镜像若在构建期固化了端点，这里的 scheduledtasks 会 404。 */
    static final String EXPOSED_ACTUATOR_ENDPOINTS = "health,info,scheduledtasks";

    private static final boolean WINDOWS = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");

    private final Kind kind;
    private final Path executable;
    private final Path runDirectory;
    private final Path log;
    private final int port;
    private final String serverUrl;
    private final String dbUsername;
    private final String dbPassword;
    private final String database;
    private final Api api;
    private Process process;
    private HttpServer studentDirectory;
    private Duration startupTime;
    private AdminSession admin;

    private PhotoLibArtifact() throws IOException {
        kind = Kind.valueOf(setting("photolib.it.target", "jar").trim().toUpperCase(Locale.ROOT));
        Path buildDirectory = Path.of(setting("photolib.it.buildDirectory", "target")).toAbsolutePath();
        String configured = setting("photolib.it.artifact", "");
        executable = configured.isBlank() ? locate(kind, buildDirectory) : Path.of(configured).toAbsolutePath();
        assertThat(executable).as("找不到被测制品（%s），请先打包，或用 -Dphotolib.it.artifact 指定", kind).isRegularFile();

        String stamp = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMddHHmmss"));
        String suffix = HexFormat.of().formatHex(randomBytes(3));
        runDirectory = buildDirectory.resolve("behavior-it").resolve(kind.name().toLowerCase(Locale.ROOT) + "-" + stamp);
        Files.createDirectories(runDirectory.resolve("work"));
        log = runDirectory.resolve("application.log");
        port = freePort();
        api = new Api(port);

        serverUrl = setting("photolib.it.db.url", "jdbc:mysql://127.0.0.1:3306").trim()
                .replaceFirst("^(jdbc:mysql://[^/?]+).*$", "$1");
        dbUsername = setting("photolib.it.db.username", "root");
        dbPassword = setting("photolib.it.db.password", "");
        database = "photolib_it_" + kind.name().toLowerCase(Locale.ROOT) + "_" + stamp + "_" + suffix;
    }

    static PhotoLibArtifact start() {
        PhotoLibArtifact artifact;
        try {
            artifact = new PhotoLibArtifact();
        } catch (IOException ex) {
            throw new IllegalStateException("准备行为测试目录失败", ex);
        }
        try {
            artifact.launch();
            return artifact;
        } catch (RuntimeException | Error ex) {
            artifact.close();
            throw ex;
        }
    }

    Kind kind() {
        return kind;
    }

    Api api() {
        return api;
    }

    int port() {
        return port;
    }

    Duration startupTime() {
        return startupTime;
    }

    /** 初始化管理员：第一次调用时完成「初始密码登录 → 强制改密」，之后复用会话。 */
    synchronized AdminSession admin() {
        if (admin == null) {
            admin = AdminSession.bootstrap(api);
        } else if (admin.isStale()) {
            admin = admin.renewed(api);
        }
        return admin;
    }

    String adminToken() {
        return admin().token();
    }

    JsonNode login(String username, String password) {
        return api.post("/auth/login", null, Api.body("username", username, "password", password));
    }

    private void launch() {
        createDatabase();
        List<String> command = new ArrayList<>();
        if (kind == Kind.JAR) {
            command.add(Path.of(System.getProperty("java.home"), "bin", WINDOWS ? "java.exe" : "java").toString());
            command.add("-Xmx1g");
            command.add("-jar");
            command.add(executable.toString());
        } else {
            command.add(executable.toString());
            command.add("-Xmx1g");
        }

        ProcessBuilder builder = new ProcessBuilder(command)
                // 工作目录用空目录：application.yml 会 import 可选的 ./.env，不能读到开发机上的真实配置。
                .directory(runDirectory.resolve("work").toFile())
                .redirectErrorStream(true)
                .redirectOutput(log.toFile());
        Map<String, String> env = builder.environment();
        // 屏蔽开发机 / runner 上可能存在的真实外部服务配置。
        for (String name : List.of("SPRING_PROFILES_ACTIVE", "SPRING_CONFIG_LOCATION", "SPRING_CONFIG_ADDITIONAL_LOCATION",
                "HTTP_PROXY", "HTTPS_PROXY", "http_proxy", "https_proxy", "JAVA_TOOL_OPTIONS",
                "OSS_ACCESS_KEY_ID", "OSS_ACCESS_KEY_SECRET", "OSS_BUCKET", "OSS_CDN_DOMAIN",
                "WECOM_CORP_ID", "WECOM_AGENT_ID", "WECOM_SECRET",
                "SMTP_HOST", "SMTP_USERNAME", "SMTP_PASSWORD",
                "DIRECTMAIL_ACCOUNT_NAME", "DIRECTMAIL_ACCESS_KEY_ID", "DIRECTMAIL_ACCESS_KEY_SECRET",
                "IDP_PUBLIC_URL", "IDP_INTERNAL_URL", "IDP_CLIENT_SECRET", "DEPLYT_PUBLIC_URL", "DEPLYT_SSO_SECRET",
                "IS_MIGRATE", "OLD_DATABASE_URL", "LEGACY_DATABASE_URL")) {
            env.remove(name);
        }
        env.put("SERVER_PORT", Integer.toString(port));
        env.put("DB_URL", serverUrl + "/" + database
                + "?useUnicode=true&characterEncoding=utf8&serverTimezone=Asia/Shanghai&allowPublicKeyRetrieval=true&useSSL=false");
        env.put("DB_USERNAME", dbUsername);
        env.put("DB_PASSWORD", dbPassword);
        // 按生产方式启动（不开 local profile），只把对象存储换成本地磁盘。
        env.put("ECI_ENABLED", "false");
        env.put("STORAGE_MODE", "local");
        env.put("LOCAL_STORAGE_DIRECTORY", runDirectory.resolve("object-storage").toString());
        env.put("LOCAL_STORAGE_PUBLIC_BASE_URL", api.origin() + "/api/v1/local-storage/objects");
        env.put("LOCAL_STORAGE_SIGNING_SECRET", HexFormat.of().formatHex(randomBytes(32)));
        env.put("PHOTO_PROCESSING_TEMPORARY_DIRECTORY", runDirectory.resolve("photo-processing").toString());
        env.put("ADMIN_BOOTSTRAP_ENABLED", "true");
        env.put("ADMIN_USERNAME", ADMIN_USERNAME);
        env.put("ADMIN_INITIAL_PASSWORD", ADMIN_INITIAL_PASSWORD);
        env.put("ADMIN_DISPLAY_NAME", "行为测试管理员");
        env.put("AUTH_SECURE_COOKIE", "true");
        env.put("MFA_ENCRYPTION_KEY", Base64.getEncoder().encodeToString(randomBytes(32)));
        env.put("MANAGEMENT_ENDPOINTS_WEB_EXPOSURE_INCLUDE", EXPOSED_ACTUATOR_ENDPOINTS);
        env.put("DATABASE_BACKUP_ENABLED", "false");
        env.put("IDP_ONLY_LOGIN", "false");

        long started = System.nanoTime();
        try {
            configureStudentDirectory(env);
            process = builder.start();
        } catch (IOException ex) {
            throw new IllegalStateException("无法启动 " + executable, ex);
        }
        awaitHealthy(Duration.ofSeconds(Long.parseLong(setting("photolib.it.startupTimeoutSeconds", "300"))));
        startupTime = Duration.ofNanos(System.nanoTime() - started);
        System.out.printf("[behavior-it] %s 已启动：%s，端口 %d，耗时 %.1fs，数据库 %s，日志 %s%n",
                kind, executable.getFileName(), port, startupTime.toMillis() / 1000.0, database, log);
    }

    /** 使用本机的测试学号目录。仅提供内部同步接口，保留原有的本地登录和账号管理流程。 */
    private void configureStudentDirectory(Map<String, String> env) throws IOException {
        studentDirectory = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        studentDirectory.createContext("/api/v1/oauth/users", exchange -> {
            String data = switch (exchange.getRequestURI().getPath()) {
                case "/api/v1/oauth/users" -> """
                        [{"sub":"it-student","username":"it_campus_b","displayName":"IT校区负责人B",
                          "email":"it-campus-b@example.test","studentId":"IT2026001"},
                         {"sub":"it-reviewer","username":"it_minister","displayName":"IT部长",
                          "email":"it-minister@example.test","studentId":"IT2026002"}]
                        """;
                case "/api/v1/oauth/users/it-student" -> "{\"studentId\":\"IT2026001\"}";
                case "/api/v1/oauth/users/it-reviewer" -> "{\"studentId\":\"IT2026002\"}";
                default -> "null";
            };
            byte[] response = ("{\"code\":\"OK\",\"data\":" + data + "}").getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, response.length);
            try (var output = exchange.getResponseBody()) {
                output.write(response);
            }
        });
        studentDirectory.start();
        env.put("IDP_INTERNAL_URL", "http://127.0.0.1:" + studentDirectory.getAddress().getPort());
        env.put("IDP_CLIENT_SECRET", HexFormat.of().formatHex(randomBytes(32)));
        env.put("PHOTOLIB_IDP_USER_SYNC_ENABLED", "false");
    }

    private void awaitHealthy(Duration timeout) {
        long deadline = System.nanoTime() + timeout.toNanos();
        String last = "无响应";
        while (System.nanoTime() < deadline) {
            if (!process.isAlive()) {
                throw new IllegalStateException(kind + " 进程启动失败，退出码 " + process.exitValue() + "\n" + logTail());
            }
            try {
                Api.Response health = api.send("GET", api.api("/actuator/health"), null, null, null);
                last = "HTTP " + health.status() + " " + health.text();
                if (health.status() == 200 && "UP".equals(health.json().path("status").asString())) return;
            } catch (RuntimeException ex) {
                last = ex.getMessage();
            }
            try {
                Thread.sleep(500);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("等待启动被中断", ex);
            }
        }
        throw new IllegalStateException(kind + " 在 " + timeout.toSeconds() + "s 内没有就绪（最后一次健康检查：" + last + "）\n"
                + logTail());
    }

    String logTail() {
        try {
            List<String> lines = Files.readAllLines(log, StandardCharsets.UTF_8);
            return "---- " + log + " 最后 120 行 ----\n"
                    + String.join("\n", lines.subList(Math.max(0, lines.size() - 120), lines.size()));
        } catch (IOException | RuntimeException ex) {
            return "（读取日志 " + log + " 失败：" + ex.getMessage() + "）";
        }
    }

    @Override
    public void close() {
        if (studentDirectory != null) studentDirectory.stop(0);
        if (process != null && process.isAlive()) {
            process.descendants().forEach(ProcessHandle::destroy);
            process.destroy();
            try {
                if (!process.waitFor(30, TimeUnit.SECONDS)) {
                    process.descendants().forEach(ProcessHandle::destroyForcibly);
                    process.destroyForcibly().waitFor(10, TimeUnit.SECONDS);
                }
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
            }
        }
        if (!Boolean.parseBoolean(setting("photolib.it.keepDatabase", "false"))) {
            executeOnServer("DROP DATABASE IF EXISTS `" + database + "`");
        }
    }

    private void createDatabase() {
        executeOnServer("CREATE DATABASE `" + database + "` CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci");
    }

    private void executeOnServer(String sql) {
        String url = serverUrl + "/?allowPublicKeyRetrieval=true&useSSL=false&connectTimeout=10000";
        try (Connection connection = DriverManager.getConnection(url, dbUsername, dbPassword);
             Statement statement = connection.createStatement()) {
            statement.execute(sql);
        } catch (SQLException ex) {
            throw new IllegalStateException("无法在 " + serverUrl + " 上执行 " + sql
                    + "（用 -Dphotolib.it.db.url / username / password 指向一个可建库的 MySQL 8）", ex);
        }
    }

    private static Path locate(Kind kind, Path buildDirectory) throws IOException {
        if (kind == Kind.NATIVE) {
            return buildDirectory.resolve(WINDOWS ? "photolib.exe" : "photolib");
        }
        try (DirectoryStream<Path> jars = Files.newDirectoryStream(buildDirectory, "photolib-backend-*.jar")) {
            for (Path jar : jars) return jar;
        }
        return buildDirectory.resolve("photolib-backend.jar");
    }

    private static int freePort() throws IOException {
        try (ServerSocket socket = new ServerSocket(0)) {
            socket.setReuseAddress(true);
            return socket.getLocalPort();
        }
    }

    private static byte[] randomBytes(int length) {
        byte[] bytes = new byte[length];
        new SecureRandom().nextBytes(bytes);
        return bytes;
    }

    static String setting(String key, String defaultValue) {
        String value = System.getProperty(key);
        if (value == null || value.isBlank()) {
            value = System.getenv(key.toUpperCase(Locale.ROOT).replace('.', '_'));
        }
        return value == null || value.isBlank() ? defaultValue : value;
    }

    /** 管理员会话。access token 15 分钟过期，超过 10 分钟就重新登录一次。 */
    record AdminSession(JsonNode initialLogin, int wrongInitialPasswordStatus, JsonNode passwordChanged,
                        String token, long issuedAtNanos) {
        static AdminSession bootstrap(Api api) {
            JsonNode login = api.post("/auth/login", null,
                    Api.body("username", ADMIN_USERNAME, "password", ADMIN_INITIAL_PASSWORD));
            String initialToken = login.path("accessToken").asString();
            int wrongInitial = api.status("PUT", "/auth/initial-password", initialToken,
                    Api.body("initialPassword", "wrong-initial", "newPassword", ADMIN_PASSWORD));
            JsonNode changed = api.put("/auth/initial-password", initialToken,
                    Api.body("initialPassword", ADMIN_INITIAL_PASSWORD, "newPassword", ADMIN_PASSWORD));
            return new AdminSession(login, wrongInitial, changed, changed.path("accessToken").asString(), System.nanoTime());
        }

        boolean isStale() {
            return System.nanoTime() - issuedAtNanos > Duration.ofMinutes(10).toNanos();
        }

        AdminSession renewed(Api api) {
            JsonNode login = api.post("/auth/login", null,
                    Api.body("username", ADMIN_USERNAME, "password", ADMIN_PASSWORD));
            return new AdminSession(initialLogin, wrongInitialPasswordStatus, passwordChanged,
                    login.path("accessToken").asString(), System.nanoTime());
        }
    }
}
