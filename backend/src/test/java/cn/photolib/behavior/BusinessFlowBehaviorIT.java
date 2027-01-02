package cn.photolib.behavior;

import cn.photolib.photo.ExifFixture;
import org.apache.poi.ss.usermodel.Cell;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.TestMethodOrder;
import org.junit.jupiter.api.extension.ExtendWith;
import tools.jackson.databind.JsonNode;

import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;

import static cn.photolib.behavior.Api.body;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * 完整业务链路（对应 scripts/qa_full_flow.ps1）：账号与权限 → 选题 / 需求状态流转 → 上传图片并由原生图片库处理 →
 * 工时退回与确认 → 采用 → XLSX / ZIP 导出 → 工资计算与导出 → 站内通知 → 审计。
 *
 * <p>步骤按顺序共享数据；任何一步在原生镜像上失败（反射、资源、JNA、POI、Locale……）都会在这里暴露。</p>
 */
@ExtendWith(PhotoLibArtifactExtension.class)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class BusinessFlowBehaviorIT {
    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");
    private static final Duration ASYNC_TIMEOUT = Duration.ofSeconds(90);
    private static final int IMAGE_WIDTH = 1600;
    private static final int IMAGE_HEIGHT = 1200;

    private final PhotoLibArtifact app;
    private final Api api;

    private String adminToken;
    private String ministerToken;
    private String campusToken;
    private String campusBToken;
    private long campusAId;
    private long campusManagerId;
    private long projectId;
    private long requestId;
    private long photographerId;
    private long jpegPhotoId;
    private long pngPhotoId;
    private String jpegSha256;
    private long adoptionId;

    BusinessFlowBehaviorIT(PhotoLibArtifact app) {
        this.app = app;
        this.api = app.api();
    }

    @Test
    @Order(1)
    void adminCreatesCampusesAndAccountsThatMustChangeTheirInitialPassword() {
        adminToken = app.adminToken();
        assertThat(api.get("/admin/eci", adminToken).path("state").asString()).isEqualTo("DISABLED");
        assertThat(api.status("POST", "/internal/eci/claim", adminToken, null))
                .as("用户令牌不能领取 ECI 任务").isEqualTo(401);

        JsonNode campusA = api.post("/campuses", adminToken, body("code", "IT-A", "name", "行为测试校区A"));
        JsonNode campusB = api.post("/campuses", adminToken, body("code", "IT-B", "name", "行为测试校区B"));
        campusAId = campusA.path("id").asLong();
        assertThat(campusA.path("enabled").asBoolean()).isTrue();
        assertThat(campusA.path("name").asString()).isEqualTo("行为测试校区A");
        assertThat(api.status("POST", "/campuses", adminToken, body("code", "IT-A", "name", "重复校区")))
                .as("校区编码唯一").isEqualTo(409);
        assertThat(api.status("POST", "/users", adminToken,
                body("username", "it_no_campus", "displayName", "无校区负责人", "role", "CAMPUS_MANAGER")))
                .as("校区负责人必须关联校区").isEqualTo(400);

        JsonNode minister = api.post("/users", adminToken, body("username", "it_minister", "displayName", "IT部长",
                "role", "MINISTER", "email", "it-minister@example.test"));
        JsonNode campusManager = api.post("/users", adminToken, body("username", "it_campus_a",
                "displayName", "IT校区负责人A", "role", "CAMPUS_MANAGER", "campusId", campusAId,
                "email", "it-campus-a@example.test"));
        JsonNode campusManagerB = api.post("/users", adminToken, body("username", "it_campus_b",
                "displayName", "IT校区负责人B", "role", "CAMPUS_MANAGER", "campusId", campusB.path("id").asLong(),
                "email", "it-campus-b@example.test"));
        assertThat(minister.path("user").path("role").asString()).isEqualTo("MINISTER");
        assertThat(minister.path("initialPassword").asString()).isNotBlank();
        assertThat(campusManager.path("user").path("campusId").asLong()).isEqualTo(campusAId);
        campusManagerId = campusManager.path("user").path("id").asLong();

        ministerToken = completeInitialPassword("it_minister", minister.path("initialPassword").asString(), "ItMinister-2026!");
        campusToken = completeInitialPassword("it_campus_a", campusManager.path("initialPassword").asString(), "ItCampusA-2026!");
        campusBToken = completeInitialPassword("it_campus_b", campusManagerB.path("initialPassword").asString(), "ItCampusB-2026!");

        assertThat(api.status("POST", "/users", ministerToken,
                body("username", "it_forbidden", "displayName", "越权", "role", "MINISTER"))).isEqualTo(403);
        assertThat(api.status("GET", "/audit-logs", campusToken, null)).isEqualTo(403);
        long adminId = app.admin().passwordChanged().path("user").path("id").asLong();
        assertThat(api.status("POST", "/users/" + adminId + "/disable", adminToken, null))
                .as("不能停用自己").isEqualTo(409);

        JsonNode users = api.get("/users?page=1&pageSize=50", adminToken);
        assertThat(users.path("total").asLong()).isEqualTo(4);
    }

    @Test
    @Order(2)
    void ministerDrivesProjectAndRequestThroughTheirStates() {
        JsonNode project = api.post("/projects", ministerToken,
                body("title", "IT-全流程选题", "description", "行为测试", "status", "DRAFT"));
        projectId = project.path("id").asLong();
        assertThat(project.path("status").asString()).isEqualTo("DRAFT");
        assertThat(api.status("POST", "/projects", ministerToken,
                body("title", "非法初态", "description", "", "status", "COMPLETED"))).isEqualTo(400);

        project = api.get("/projects/" + projectId, ministerToken);
        project = api.put("/projects/" + projectId, ministerToken, body("title", "IT-全流程选题",
                "description", "已更新的测试说明", "version", project.path("version").asLong()));
        assertThat(project.path("description").asString()).isEqualTo("已更新的测试说明");
        project = api.post("/projects/" + projectId + "/status", ministerToken,
                body("status", "ACTIVE", "version", project.path("version").asLong()));
        assertThat(project.path("status").asString()).isEqualTo("ACTIVE");

        String deadline = LocalDateTime.now(SHANGHAI).plusDays(7).withNano(0).format(DateTimeFormatter.ISO_LOCAL_DATE_TIME);
        JsonNode request = api.post("/projects/" + projectId + "/requests", ministerToken, body(
                "title", "IT-A 校园活动图片需求", "description", "完整流程测试需求",
                "campusId", campusAId, "requiredCount", 1, "deadline", deadline));
        requestId = request.path("id").asLong();
        assertThat(request.path("status").asString()).isEqualTo("DRAFT");
        assertThat(api.status("POST", "/projects/" + projectId + "/requests", ministerToken, body(
                "title", "", "description", "", "campusId", campusAId, "requiredCount", 0,
                "deadline", LocalDateTime.now(SHANGHAI).minusDays(1).withNano(0).format(DateTimeFormatter.ISO_LOCAL_DATE_TIME))))
                .isEqualTo(400);

        request = api.get("/requests/" + requestId, ministerToken);
        request = api.post("/requests/" + requestId + "/publish", ministerToken,
                body("version", request.path("version").asLong()));
        assertThat(request.path("status").asString()).isEqualTo("PUBLISHED");
        assertThat(api.status("POST", "/requests/" + requestId + "/accept", campusBToken, null))
                .as("其他校区不能接受").isEqualTo(403);
        request = api.post("/requests/" + requestId + "/accept", campusToken, null);
        assertThat(request.path("status").asString()).isEqualTo("ACCEPTED");
        assertThat(api.status("POST", "/requests/" + requestId + "/accept", campusToken, null)).isEqualTo(409);

        JsonNode photographer = api.post("/campus-members", campusToken, body("name", "测试摄影师", "studentId", "IT2026001"));
        photographerId = photographer.path("id").asLong();
        assertThat(photographer.path("studentId").asString()).isEqualTo("IT2026001");
    }

    @Test
    @Order(3)
    void uploadedPhotosAreValidatedAndProcessedByTheNativeImageLibrary() throws IOException {
        byte[] jpeg = ExifFixture.withFocus(SampleImages.jpeg(IMAGE_WIDTH, IMAGE_HEIGHT, 42),
                IMAGE_WIDTH, IMAGE_HEIGHT, 1);
        jpegSha256 = SampleImages.sha256(jpeg);
        jpegPhotoId = uploadAndProcess("活动全景.jpg", "image/jpeg", jpeg, "IT活动全景", List.of("IT", "活动"));
        pngPhotoId = uploadAndProcess("活动海报.png", "image/png", SampleImages.png(800, 600, 7), "IT活动海报", List.of("IT"));

        JsonNode photo = api.get("/photos/" + jpegPhotoId, campusToken);
        assertThat(photo.path("width").asInt()).as("尺寸由原生图片库读取").isEqualTo(IMAGE_WIDTH);
        assertThat(photo.path("height").asInt()).isEqualTo(IMAGE_HEIGHT);
        assertThat(photo.path("title").asString()).isEqualTo("IT活动全景");
        String infoPath = "/photos/" + jpegPhotoId + "/technical-info";
        JsonNode info = api.get(infoPath, campusToken);
        assertThat(info.path("bitDepth").asInt()).isEqualTo(8);
        assertThat(info.path("capture").path("model").asString()).isEqualTo("Camera");
        assertThat(info.path("capture").path("iso").asInt()).isEqualTo(640);
        assertThat(info.path("focusAreas").size()).isEqualTo(1);
        assertThat(info.path("focusAreas").get(0).path("x").asDouble()).isEqualTo(.25);
        assertThat(info.path("focusAreas").get(0).path("kind").asString()).isEqualTo("POSITION");
        assertThat(info.toString()).doesNotContain("Private");
        assertThat(api.get("/photos/" + pngPhotoId + "/technical-info", campusToken)
                .path("hasAlpha").asBoolean()).isTrue();
        assertThat(api.status("GET", infoPath, campusBToken, null)).isEqualTo(403);
        assertThat(api.status("GET", infoPath, null, null)).isEqualTo(401);

        String thumbnailUrl = photo.path("thumbnailUrl").asString();
        assertThat(thumbnailUrl).as("预览图地址").isNotBlank();
        Api.Response thumbnail = api.fetch(thumbnailUrl);
        assertThat(thumbnail.status()).isEqualTo(200);
        assertThat(SampleImages.sniff(thumbnail.body())).isIn("image/jpeg", "image/webp", "image/avif", "image/png");
        BufferedImage decoded = SampleImages.decode(thumbnail.body());
        if (decoded != null) {
            assertThat(Math.max(decoded.getWidth(), decoded.getHeight())).isLessThanOrEqualTo(IMAGE_WIDTH);
            assertThat(decoded.getWidth() * IMAGE_HEIGHT).as("预览图保持宽高比")
                    .isCloseTo(decoded.getHeight() * IMAGE_WIDTH, org.assertj.core.data.Percentage.withPercentage(2));
        }

        JsonNode download = api.post("/photos/" + jpegPhotoId + "/download-url", campusToken, null);
        Api.Response original = api.fetch(download.path("downloadUrl").asString());
        assertThat(original.status()).isEqualTo(200);
        assertThat(SampleImages.sha256(original.body())).as("原图下载后 SHA-256 不变").isEqualTo(jpegSha256);

        // 无内嵌预览的 96×64 Bayer DNG，方向 6。即使小于压缩阈值，也必须显影后交付。
        long rawPhotoId;
        try (var raw = getClass().getResourceAsStream("/camera/portrait.dng")) {
            assertThat(raw).isNotNull();
            rawPhotoId = uploadAndProcess("竖版.dng", "image/x-camera-raw", raw.readAllBytes(), "IT竖版", List.of("IT"));
        }
        JsonNode rawDownload = api.post("/photos/" + rawPhotoId + "/download-url", campusToken, null);
        Api.Response developed = api.fetch(rawDownload.path("downloadUrl").asString());
        assertThat(developed.status()).isEqualTo(200);
        assertThat(SampleImages.sniff(developed.body())).isEqualTo("image/jpeg");
        assertThat(developed.body()).as("RawLab 每行 4 个 MCU 重启")
                .containsSequence((byte) 0xff, (byte) 0xdd, (byte) 0, (byte) 4, (byte) 0, (byte) 4);
        BufferedImage portrait = SampleImages.decode(developed.body());
        assertThat(portrait).isNotNull();
        assertThat(portrait.getWidth()).isEqualTo(64);
        assertThat(portrait.getHeight()).isEqualTo(96);

        String takenAt = LocalDateTime.now(SHANGHAI).minusDays(1).withNano(0).format(DateTimeFormatter.ISO_LOCAL_DATE_TIME);
        assertThat(api.status("POST", "/photos/upload-tickets", campusToken, body("requestId", requestId,
                "projectId", projectId, "fileName", "bad.svg", "contentType", "image/svg+xml", "size", 10,
                "sha256", "0".repeat(64), "photographerContactId", photographerId, "takenAt", takenAt)))
                .as("不支持的类型").isEqualTo(415);
        assertThat(api.status("POST", "/photos/upload-tickets", campusBToken, body("requestId", requestId,
                "projectId", projectId, "fileName", "x.jpg", "contentType", "image/jpeg", "size", jpeg.length,
                "sha256", jpegSha256, "photographerContactId", photographerId, "takenAt", takenAt)))
                .as("非参与校区不能上传").isEqualTo(403);
    }

    @Test
    @Order(4)
    void worklogsAreRejectedCorrectedAndConfirmed() {
        // 用昨天（上海）：WorklogRequest 的 @PastOrPresent 与 WorklogService 按 JVM 默认时区判断「今天」，
        // 被测进程跑在 UTC 的 runner 上时，北京时间 0~8 点填「今天」会被当成未来日期拒绝（400）。
        // 这是应用自身的时区问题，不是 JAR / 原生镜像的差异，这里避开它，让套件与运行时刻无关。
        String workDate = LocalDate.now(SHANGHAI).minusDays(1).toString();
        assertThat(api.status("POST", "/requests/" + requestId + "/worklogs", campusToken, body("workDate", workDate,
                "memberContactId", photographerId, "shootingMinutes", 0, "retouchingMinutes", 0,
                "remark", "非法零工时", "status", "DRAFT"))).isEqualTo(400);
        assertThat(api.status("POST", "/requests/" + requestId + "/worklogs", campusBToken, body("workDate", workDate,
                "memberContactId", photographerId, "shootingMinutes", 10, "retouchingMinutes", 0,
                "remark", "非参与人", "status", "DRAFT"))).isEqualTo(403);

        JsonNode worklog = api.post("/requests/" + requestId + "/worklogs", campusToken, body("workDate", workDate,
                "memberContactId", photographerId, "shootingMinutes", 60, "retouchingMinutes", 30,
                "remark", "初次填报", "status", "DRAFT"));
        long worklogId = worklog.path("id").asLong();
        assertThat(worklog.path("status").asString()).isEqualTo("DRAFT");
        worklog = find(api.get("/worklogs?requestId=" + requestId, campusToken).path("items"), worklogId);
        worklog = api.post("/worklogs/" + worklogId + "/submit", campusToken, body("version", worklog.path("version").asLong()));
        assertThat(worklog.path("status").asString()).isEqualTo("SUBMITTED");
        assertThat(api.status("PUT", "/worklogs/" + worklogId + "?version=" + worklog.path("version").asLong(), campusToken,
                body("workDate", workDate, "memberContactId", photographerId, "shootingMinutes", 70,
                        "retouchingMinutes", 30, "remark", "不应成功", "status", "DRAFT"))).isEqualTo(409);

        worklog = api.post("/worklogs/" + worklogId + "/reject", ministerToken,
                body("reason", "请重新核对工时", "version", worklog.path("version").asLong()));
        assertThat(worklog.path("status").asString()).isEqualTo("REJECTED");
        assertThat(worklog.path("rejectReason").asString()).isEqualTo("请重新核对工时");
        worklog = api.put("/worklogs/" + worklogId + "?version=" + worklog.path("version").asLong(), campusToken,
                body("workDate", workDate, "memberContactId", photographerId, "shootingMinutes", 75,
                        "retouchingMinutes", 45, "remark", "复核后修改", "status", "DRAFT"));
        worklog = api.post("/worklogs/" + worklogId + "/submit", campusToken, body("version", worklog.path("version").asLong()));
        assertThat(worklog.path("shootingMinutes").asInt()).isEqualTo(75);
        worklog = api.post("/worklogs/" + worklogId + "/confirm", ministerToken, body("version", worklog.path("version").asLong()));
        assertThat(worklog.path("status").asString()).isEqualTo("CONFIRMED");
        // A 代填，学号属于 B。通过本地测试认证中心绑定学号后，只有 B 的个人列表包含工时。
        api.post("/auth/idp/sync/refresh", adminToken, null);
        assertThat(api.get("/worklogs/mine/availability", campusBToken).asBoolean()).isTrue();
        assertThat(api.get("/worklogs/mine/availability", campusToken).asBoolean()).isFalse();
        assertThat(api.get("/worklogs/mine", campusToken).path("studentIdProblem").asString()).isNotBlank();
        assertThat(api.status("GET", "/worklogs/mine?scope=REVIEWED", campusBToken, null)).isEqualTo(403);
        JsonNode mine = api.get("/worklogs/mine?projectId=" + projectId + "&status=CONFIRMED"
                + "&dateField=WORK_DATE&from=" + workDate + "&to=" + workDate, campusBToken);
        JsonNode line = find(mine.path("records").path("items"), worklogId);
        assertThat(mine.path("records").path("total").asInt()).isEqualTo(1);
        assertThat(mine.path("totals").path(0).path("minutes").asInt()).isEqualTo(120);
        assertThat(line.path("history").size()).isEqualTo(4);
        assertThat(line.path("history").path(1).path("reason").asString()).isEqualTo("请重新核对工时");
        assertThat(line.path("submittedAt")).isEqualTo(line.path("history").path(2).path("at"));
        assertThat(line.path("history").path(1).path("reviewedByMe").asBoolean()).isFalse();
        assertThat(api.get("/worklogs/mine", ministerToken).path("records").path("total").asInt()).isZero();
        for (String action : List.of("CONFIRMED", "REJECTED")) {
            JsonNode reviewed = api.get("/worklogs/mine?scope=REVIEWED&reviewAction=" + action
                    + "&status=CONFIRMED&projectId=" + projectId, ministerToken);
            assertThat(reviewed.path("records").path("total").asInt()).isEqualTo(1);
            JsonNode history = find(reviewed.path("records").path("items"), worklogId).path("history");
            assertThat(history.path(1).path("reviewedByMe").asBoolean()).isTrue();
            assertThat(history.path(3).path("reviewedByMe").asBoolean()).isTrue();
        }
        assertThat(api.get("/worklogs/mine?projectId=" + projectId, adminToken)
                .path("records").path("total").asInt()).isZero();
        assertThat(api.status("POST", "/worklogs/" + worklogId + "/confirm", ministerToken,
                body("version", worklog.path("version").asLong()))).isEqualTo(409);
    }

    @Test
    @Order(5)
    void requestCompletesAndPhotoIsAdopted() {
        JsonNode request = api.get("/requests/" + requestId, campusToken);
        request = api.post("/requests/" + requestId + "/submit", campusToken, body("version", request.path("version").asLong()));
        assertThat(request.path("status").asString()).isEqualTo("SUBMITTED");
        assertThat(api.status("POST", "/requests/" + requestId + "/submit", campusToken,
                body("version", request.path("version").asLong()))).isEqualTo(409);
        request = api.post("/requests/" + requestId + "/complete", ministerToken, body("version", request.path("version").asLong()));
        assertThat(request.path("status").asString()).isEqualTo("COMPLETED");

        JsonNode adoptions = api.post("/projects/" + projectId + "/adoptions", ministerToken,
                body("photoIds", List.of(jpegPhotoId), "remark", "用于行为测试"));
        assertThat(adoptions.isArray()).isTrue();
        assertThat(adoptions.size()).isEqualTo(1);
        assertThat(adoptions.get(0).path("photoId").asLong()).isEqualTo(jpegPhotoId);
        adoptionId = adoptions.get(0).path("id").asLong();
        assertThat(api.status("POST", "/projects/" + projectId + "/adoptions", ministerToken,
                body("photoIds", List.of(jpegPhotoId), "remark", "重复采用"))).isEqualTo(409);
        assertThat(api.status("POST", "/projects/" + projectId + "/adoptions", campusBToken,
                body("photoIds", List.of(jpegPhotoId), "remark", "越权采用"))).isEqualTo(403);

        JsonNode ranking = api.get("/statistics/adoptions/ranking?projectId=" + projectId, ministerToken);
        assertThat(ranking.get(0).path("photographerStudentId").asString()).isEqualTo("IT2026001");
        assertThat(ranking.get(0).path("adoptedCount").asLong()).isEqualTo(1);
        assertThat(api.status("DELETE", "/photos/" + jpegPhotoId, campusToken, null)).as("已采用的图片不能删").isEqualTo(409);

        api.post("/photos/" + jpegPhotoId + "/archive", ministerToken, null);
        assertThat(api.post("/photos/" + jpegPhotoId + "/restore", ministerToken, null).path("status").asString())
                .isEqualTo("AVAILABLE");

        JsonNode project = api.get("/projects/" + projectId, ministerToken);
        project = api.post("/projects/" + projectId + "/status", ministerToken,
                body("status", "COMPLETED", "version", project.path("version").asLong()));
        assertThat(project.path("status").asString()).isEqualTo("COMPLETED");

        JsonNode members = api.get("/statistics/members?projectId=" + projectId + "&userId=" + campusManagerId, ministerToken);
        assertThat(members.size()).isEqualTo(1);
        assertThat(members.get(0).path("totalMinutes").asInt()).as("只计入已确认工时").isEqualTo(120);
    }

    @Test
    @Order(6)
    void statisticsAreExportedAsXlsxAndPhotosAsZip() throws IOException {
        assertThat(api.status("POST", "/statistics/members/export", campusToken,
                body("projectId", projectId, "format", "XLSX"))).isEqualTo(403);
        JsonNode job = api.post("/statistics/members/export", ministerToken, body(
                "from", LocalDate.now(SHANGHAI).minusDays(30).toString(), "to", LocalDate.now(SHANGHAI).plusDays(1).toString(),
                "projectId", projectId, "campusId", campusAId, "format", "XLSX"));
        JsonNode view = awaitExport(job.path("id").asString());
        assertThat(view.path("job").path("status").asString()).as(view.toString()).isEqualTo("SUCCEEDED");
        Api.Response xlsx = api.fetch(view.path("downloadUrl").asString());
        assertThat(xlsx.status()).isEqualTo(200);
        assertThat(workbookText(xlsx.body())).as("XLSX（Apache POI / XMLBeans）可解析且含中文表头")
                .anyMatch(text -> text.matches(".*\\p{IsHan}.*"));

        JsonNode zipJob = api.post("/photos/batch-download", ministerToken,
                body("photoIds", List.of(jpegPhotoId, pngPhotoId), "purpose", "行为测试"));
        JsonNode zipView = awaitExport(zipJob.path("id").asString());
        assertThat(zipView.path("job").path("status").asString()).as(zipView.toString()).isEqualTo("SUCCEEDED");
        Api.Response zip = api.fetch(zipView.path("downloadUrl").asString());
        assertThat(zip.status()).isEqualTo(200);
        assertThat(zipEntries(zip.body())).hasSize(2);
        assertThat(api.status("POST", "/photos/batch-download", ministerToken,
                body("photoIds", List.of(), "purpose", "空列表"))).isEqualTo(400);
    }

    @Test
    @Order(7)
    void salaryIsCalculatedWithAPerProjectFormulaAndExported() throws IOException {
        String from = LocalDate.now(SHANGHAI).minusDays(30).toString();
        String to = LocalDate.now(SHANGHAI).plusDays(1).toString();
        JsonNode reference = api.get("/salary-calculations/formula", adminToken);
        String defaultFormula = reference.path("defaultFormula").asString();
        assertThat(defaultFormula).isNotBlank();
        assertThat(reference.path("variables").size()).isGreaterThan(0);
        assertThat(reference.path("functions").size()).isGreaterThan(0);

        // 选题单独的公式只有和统一公式不同才会落库。
        String projectFormula = "(" + defaultFormula + ") * 2";
        for (String formula : List.of(defaultFormula, projectFormula)) {
            JsonNode check = api.post("/salary-calculations/formula/check", adminToken, body("formula", formula));
            assertThat(check.path("valid").asBoolean()).as("%s -> %s", formula, check).isTrue();
        }

        JsonNode options = api.get("/salary-calculations/projects?from=" + from + "&to=" + to, adminToken);
        JsonNode option = null;
        for (JsonNode candidate : options) {
            if (candidate.path("projectId").asLong() == projectId) option = candidate;
        }
        assertThat(option).as("本期可结算的选题应包含 %d：%s", projectId, options).isNotNull();

        JsonNode summary = api.post("/salary-calculations", adminToken, body("from", from, "to", to,
                "formula", defaultFormula,
                "projectFormulas", List.of(body("key", option.path("key").asString(), "formula", projectFormula))));
        long calculationId = summary.path("id").asLong();
        assertThat(summary.path("customFormulaProjectCount").asInt()).isEqualTo(1);
        assertThat(summary.path("memberCount").asInt()).isGreaterThan(0);

        // 返回 List<ProjectFormula>：原生镜像需要 ProjectFormula[] 的反射注册（#214 修过的 500）。
        JsonNode after = api.get("/salary-calculations/formula", adminToken);
        assertThat(after.path("lastProjectFormulas").size()).isEqualTo(1);
        assertThat(after.path("lastProjectFormulas").get(0).path("key").asString()).isEqualTo(option.path("key").asString());
        assertThat(after.path("lastProjectFormulas").get(0).path("formula").asString()).isEqualTo(projectFormula);

        JsonNode detail = api.get("/salary-calculations/" + calculationId, adminToken);
        assertThat(detail.path("members").size()).isGreaterThan(0);

        Api.Response export = api.fetch("/api/v1/salary-calculations/" + calculationId + "/export", adminToken);
        assertThat(export.status()).as(export.text()).isEqualTo(200);
        assertThat(export.header("Content-Disposition")).contains("filename*=UTF-8''");
        assertThat(workbookText(export.body())).anyMatch(text -> text.matches(".*\\p{IsHan}.*"));
    }

    @Test
    @Order(8)
    void inAppNotificationsAndAuditTrailRecordTheFlow() {
        JsonNode notifications = api.get("/notifications", campusToken);
        Set<String> events = new java.util.HashSet<>();
        for (JsonNode notification : notifications) events.add(notification.path("eventType").asString());
        assertThat(events).contains("ACCOUNT_CREATED", "REQUEST_PUBLISHED", "WORKLOG_REJECTED", "WORKLOG_CONFIRMED");

        assertThat(api.get("/notifications/unread-count", campusToken).path("count").asLong()).isGreaterThan(0);
        api.post("/notifications/" + notifications.get(0).path("id").asLong() + "/read", campusToken, null);
        api.post("/notifications/read-all", campusToken, null);
        assertThat(api.get("/notifications/unread-count", campusToken).path("count").asLong()).isZero();

        JsonNode delivered = api.get("/notification-logs?status=SENT", adminToken);
        assertThat(delivered.path("items").size()).as("隔离环境不向外部通道投递").isZero();
        assertThat(api.status("GET", "/notification-logs", ministerToken, null)).isEqualTo(403);

        JsonNode audit = api.get("/audit-logs", adminToken);
        assertThat(audit.path("total").asLong()).isGreaterThan(10);
        assertThat(api.status("GET", "/audit-logs", ministerToken, null)).isEqualTo(403);
    }

    @Test
    @Order(9)
    void onlyAdminCanReopenACompletedProject() {
        JsonNode project = api.get("/projects/" + projectId, ministerToken);
        assertThat(api.status("DELETE", "/projects/" + projectId + "/adoptions/" + adoptionId, ministerToken, null))
                .as("已完成选题的采用记录锁定").isEqualTo(409);
        assertThat(api.status("POST", "/projects/" + projectId + "/reopen", ministerToken,
                body("reason", "部长不应有权限", "version", project.path("version").asLong()))).isEqualTo(403);
        project = api.post("/projects/" + projectId + "/reopen", adminToken,
                body("reason", "行为测试重新开放", "version", project.path("version").asLong()));
        assertThat(project.path("status").asString()).isEqualTo("ACTIVE");
    }

    @Test
    @Order(10)
    void publicPhotosCanBeUploadedFromBothLibraryAndOpenProject() {
        String takenAt = LocalDateTime.now(SHANGHAI).minusDays(1).withNano(0).format(DateTimeFormatter.ISO_LOCAL_DATE_TIME);
        byte[] libraryImg = SampleImages.jpeg(640, 480, 101);
        JsonNode libTicket = api.post("/photos/upload-tickets", adminToken, body(
                "fileName", "library-public.jpg", "contentType", "image/jpeg", "size", libraryImg.length,
                "sha256", SampleImages.sha256(libraryImg), "publicPhoto", true, "takenAt", takenAt));
        Api.Response libPut = api.upload(libTicket.path("uploadUrl").asString(), libraryImg,
                libTicket.path("contentType").asString());
        assertThat(libPut.status()).as(libPut.text()).isBetween(200, 299);
        long libPhotoId = libTicket.path("photoId").asLong();
        api.post("/photos/" + libPhotoId + "/complete-upload", adminToken,
                body("title", "图库公共照片", "description", "公共素材", "tags", List.of("公共")));
        JsonNode libPhoto = Api.waitUntil(() -> api.get("/photos/" + libPhotoId, adminToken),
                value -> Set.of("AVAILABLE", "FAILED").contains(value.path("status").asString()), ASYNC_TIMEOUT);
        assertThat(libPhoto.path("status").asString()).isEqualTo("AVAILABLE");
        assertThat(libPhoto.path("photographerName").asString()).isEqualTo("公共照片");
        assertThat(libPhoto.path("photographerStudentId").asString()).isEmpty();
        List<String> photographers = new ArrayList<>();
        api.get("/photos/photographers", adminToken).forEach(node -> photographers.add(node.asString()));
        assertThat(photographers).contains("公共照片");

        JsonNode openProjects = api.get("/open-project-uploads/projects", adminToken);
        JsonNode openProject = find(openProjects, projectId);
        assertThat(openProject.path("publicPhotosOnly").asBoolean()).isFalse();
        JsonNode openTags = api.get("/open-project-uploads/projects/" + projectId + "/tags", adminToken);
        assertThat(openTags.path("publicPhotosOnly").asBoolean()).isFalse();
        assertThat(openTags.path("hasPersonalPhotos").asBoolean()).isFalse();

        byte[] openImg = SampleImages.jpeg(640, 480, 202);
        JsonNode openTicket = api.post("/open-project-uploads/projects/" + projectId + "/upload-tickets", adminToken,
                body("fileName", "open-public.jpg", "contentType", "image/jpeg", "size", openImg.length,
                        "sha256", SampleImages.sha256(openImg), "takenAt", takenAt, "publicPhoto", true));
        Api.Response openPut = api.upload(openTicket.path("uploadUrl").asString(), openImg,
                openTicket.path("contentType").asString());
        assertThat(openPut.status()).as(openPut.text()).isBetween(200, 299);
        long openPhotoId = openTicket.path("photoId").asLong();
        api.post("/open-project-uploads/uploads/" + openPhotoId + "/complete", adminToken,
                body("title", "开放项目公共照片", "tags", List.of("公共素材")));
        JsonNode openStatus = Api.waitUntil(() -> api.get("/open-project-uploads/uploads/" + openPhotoId, adminToken),
                value -> !value.path("status").asString().equals("PROCESSING"), ASYNC_TIMEOUT);
        assertThat(openStatus.path("status").asString()).isEqualTo("AVAILABLE");

        JsonNode ownPhotos = api.get("/open-project-uploads/projects/" + projectId + "/photos", adminToken);
        JsonNode ownPhoto = find(ownPhotos.path("items"), openPhotoId);
        assertThat(ownPhoto.path("publicPhoto").asBoolean()).isTrue();
        JsonNode retagged = api.put("/open-project-uploads/uploads/" + openPhotoId + "/tags", adminToken,
                body("tags", List.of("公共素材", "校园")));
        List<String> updatedTags = new ArrayList<>();
        retagged.path("tags").forEach(node -> updatedTags.add(node.asString()));
        assertThat(updatedTags).containsExactly("公共素材", "校园");
    }

    @Test
    @Order(11)
    void zipUploadKeepsFolderTagsAndReportsFailuresWithoutSendingEveryItem() throws IOException {
        var bytes = new ByteArrayOutputStream();
        byte[] jpeg = SampleImages.jpeg(640, 480, 310);
        try (var zip = new ZipOutputStream(bytes)) {
            for (String name : List.of("现场/第一张.jpg", "现场/重复.jpg")) {
                zip.putNextEntry(new ZipEntry(name));
                zip.write(jpeg);
                zip.closeEntry();
            }
            zip.putNextEntry(new ZipEntry("现场/第二张.png"));
            zip.write(SampleImages.png(320, 240, 311));
            zip.closeEntry();
        }
        JsonNode ticket = api.post("/photos/batch-upload-tickets", adminToken, body(
                "mode", "ZIP", "archiveFileName", "现场.zip", "archiveSize", bytes.size()));
        JsonNode upload = ticket.path("tickets").path(0);
        Api.Response put = api.upload(upload.path("uploadUrl").asString(), bytes.toByteArray(),
                upload.path("contentType").asString());
        assertThat(put.status()).as(put.text()).isBetween(200, 299);
        String route = "/photos/batches/" + ticket.path("batchId").asString();
        String progress = route + "?compact=true";
        api.post(route + "/complete-upload", adminToken, null);
        assertThat(api.status("GET", progress, ministerToken, null)).isEqualTo(403);
        JsonNode staged = Api.waitUntil(() -> api.get(progress, adminToken),
                view -> !view.path("batch").path("status").asString().equals("PROCESSING"), ASYNC_TIMEOUT);
        assertThat(staged.path("batch").path("status").asString()).isEqualTo("WAITING_METADATA");
        assertThat(staged.path("items").size()).isEqualTo(3);
        var itemTags = new ArrayList<java.util.Map<String, Object>>();
        for (JsonNode item : staged.path("items")) {
            assertThat(item.has("tempObjectKey") || item.has("sha256")).isFalse();
            assertThat(item.path("folderPath").asString()).isEqualTo("现场");
            itemTags.add(body("itemId", item.path("id").asLong(), "tags", List.of("现场")));
        }
        JsonNode submitted = api.put(route + "/metadata?compact=true", adminToken, body(
                "publicPhoto", true, "takenAt", "2025-02-01T12:00:00", "itemTags", itemTags));
        assertThat(submitted.path("items").size()).isZero();
        JsonNode done = Api.waitUntil(() -> api.get(progress, adminToken),
                view -> !view.path("batch").path("status").asString().equals("PROCESSING"), ASYNC_TIMEOUT);
        assertThat(done.path("batch").path("status").asString()).isEqualTo("PARTIALLY_SUCCEEDED");
        assertThat(done.path("batch").path("successCount").asInt()).isEqualTo(2);
        assertThat(done.path("batch").path("failureCount").asInt()).isOne();
        assertThat(done.path("items").size()).isOne();
        assertThat(done.path("items").path(0).path("originalFileName").asString()).isEqualTo("重复.jpg");
        JsonNode legacy = api.get(route, adminToken);
        assertThat(legacy.path("items").size()).isEqualTo(3);
        long first = legacy.path("items").path(0).path("photoId").asLong();
        assertThat(api.get("/photos/" + first, adminToken).path("tags").path(0).asString()).isEqualTo("现场");
    }

    private String completeInitialPassword(String username, String initialPassword, String newPassword) {
        JsonNode login = app.login(username, initialPassword);
        assertThat(login.path("mustChangePassword").asBoolean()).isTrue();
        JsonNode changed = api.put("/auth/initial-password", login.path("accessToken").asString(),
                body("initialPassword", initialPassword, "newPassword", newPassword));
        String token = changed.path("accessToken").asString();
        assertThat(token).isNotBlank();
        return token;
    }

    private long uploadAndProcess(String fileName, String contentType, byte[] content, String title, List<String> tags) {
        String takenAt = LocalDateTime.now(SHANGHAI).minusDays(1).withNano(0).format(DateTimeFormatter.ISO_LOCAL_DATE_TIME);
        JsonNode ticket = api.post("/photos/upload-tickets", campusToken, body("requestId", requestId, "projectId", projectId,
                "fileName", fileName, "contentType", contentType, "size", content.length,
                "sha256", SampleImages.sha256(content), "photographerContactId", photographerId, "takenAt", takenAt));
        assertThat(ticket.path("method").asString()).isEqualTo("PUT");
        Api.Response put = api.upload(ticket.path("uploadUrl").asString(), content, ticket.path("contentType").asString());
        assertThat(put.status()).as(put.text()).isBetween(200, 299);

        long photoId = ticket.path("photoId").asLong();
        api.post("/photos/" + photoId + "/complete-upload", campusToken,
                body("title", title, "description", "行为测试图片", "tags", tags));
        JsonNode photo = Api.waitUntil(() -> api.get("/photos/" + photoId, campusToken),
                value -> Set.of("AVAILABLE", "FAILED").contains(value.path("status").asString()), ASYNC_TIMEOUT);
        assertThat(photo.path("status").asString()).as("%s 处理结果：%s", fileName, photo).isEqualTo("AVAILABLE");
        return photoId;
    }

    private JsonNode awaitExport(String jobId) {
        return Api.waitUntil(() -> api.get("/export-jobs/" + jobId, ministerToken),
                value -> Set.of("SUCCEEDED", "FAILED").contains(value.path("job").path("status").asString()), ASYNC_TIMEOUT);
    }

    private static JsonNode find(JsonNode items, long id) {
        for (JsonNode item : items) {
            if (item.path("id").asLong() == id) return item;
        }
        throw new AssertionError("列表中没有 id=" + id + "：" + items);
    }

    private static List<String> workbookText(byte[] content) throws IOException {
        List<String> texts = new ArrayList<>();
        try (XSSFWorkbook workbook = new XSSFWorkbook(new ByteArrayInputStream(content))) {
            assertThat(workbook.getNumberOfSheets()).isGreaterThan(0);
            for (Sheet sheet : workbook) {
                for (Row row : sheet) {
                    for (Cell cell : row) texts.add(cell.toString());
                }
            }
        }
        assertThat(texts).isNotEmpty();
        return texts;
    }

    private static List<String> zipEntries(byte[] content) throws IOException {
        List<String> names = new ArrayList<>();
        try (ZipInputStream zip = new ZipInputStream(new ByteArrayInputStream(content))) {
            for (ZipEntry entry; (entry = zip.getNextEntry()) != null; ) {
                if (!entry.isDirectory()) names.add(entry.getName());
            }
        }
        return names;
    }
}
