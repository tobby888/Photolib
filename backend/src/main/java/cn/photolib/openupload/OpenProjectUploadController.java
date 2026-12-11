package cn.photolib.openupload;

import cn.photolib.audit.AuditAction;
import cn.photolib.audit.AuditSkip;
import cn.photolib.auth.AuthenticatedUser;
import cn.photolib.common.api.ApiResponse;
import cn.photolib.common.api.PageResponse;
import cn.photolib.photo.PhotoTags;
import cn.photolib.photo.batch.BatchUploadController.ItemTagsRequest;
import cn.photolib.photo.batch.BatchUploadService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.PastOrPresent;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import lombok.RequiredArgsConstructor;
import org.springframework.aot.hint.MemberCategory;
import org.springframework.aot.hint.RuntimeHints;
import org.springframework.aot.hint.RuntimeHintsRegistrar;
import org.springframework.context.annotation.ImportRuntimeHints;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;

/**
 * 开放项目上传页的接口，规则见 {@link OpenProjectUploadService}。所有接口都只作用于当前登录的本人：
 * 请求里没有「替谁传 / 替谁报」的字段，拍摄者和申报人由服务端按账号解析；上传图片时可以显式勾选
 * {@code publicPhoto=true} 作为公共照片上传（不属于任何成员、不计被引、不能申报工时）。
 */
@RestController
@RequestMapping("/open-project-uploads")
@PreAuthorize("hasAuthority('PROJECT_OPEN_UPLOAD')")
@RequiredArgsConstructor
@Validated
@ImportRuntimeHints(OpenProjectUploadController.Hints.class)
public class OpenProjectUploadController {
    private final OpenProjectUploadService service;

    @GetMapping("/me")
    ApiResponse<OpenProjectUploadService.Me> me(@AuthenticationPrincipal AuthenticatedUser user) {
        return ApiResponse.ok(service.me(user));
    }

    @AuditAction("补录本人学号")
    @PutMapping("/me/student-id")
    ApiResponse<OpenProjectUploadService.Me> fillStudentId(@Valid @RequestBody StudentIdRequest request,
                                                           @AuthenticationPrincipal AuthenticatedUser user) {
        return ApiResponse.ok(service.fillStudentId(user, request.studentId()));
    }

    @GetMapping("/projects")
    ApiResponse<List<OpenProjectUploadService.OpenProject>> projects(@AuthenticationPrincipal AuthenticatedUser user) {
        return ApiResponse.ok(service.projects(user));
    }

    @GetMapping("/projects/{projectId}/tags")
    ApiResponse<OpenProjectUploadService.ProjectTags> tags(@PathVariable Long projectId,
                                                           @AuthenticationPrincipal AuthenticatedUser user) {
        return ApiResponse.ok(service.projectTags(user, projectId));
    }

    @GetMapping("/projects/{projectId}/photos")
    ApiResponse<PageResponse<OpenProjectUploadService.OwnPhoto>> photos(
            @PathVariable Long projectId,
            @RequestParam(defaultValue = "1") @Min(1) int page,
            @RequestParam(defaultValue = "24") @Min(1) @Max(100) int pageSize,
            @AuthenticationPrincipal AuthenticatedUser user) {
        return ApiResponse.ok(service.ownPhotos(user, projectId, page, pageSize));
    }

    @AuditSkip("每张图先签上传票据再完成上传，完成那一步另有记录")
    @PostMapping("/projects/{projectId}/upload-tickets")
    ApiResponse<OpenProjectUploadService.UploadTicket> ticket(@PathVariable Long projectId,
                                                              @Valid @RequestBody UploadTicketRequest request,
                                                              @AuthenticationPrincipal AuthenticatedUser user) {
        return ApiResponse.ok(service.createTicket(user, projectId, new OpenProjectUploadService.TicketCommand(
                request.fileName(), request.contentType(), request.size(), request.sha256(),
                request.takenAt(), request.publicPhoto())));
    }

    @AuditAction("向开放项目上传图片")
    @PostMapping("/uploads/{photoId}/complete")
    ApiResponse<OpenProjectUploadService.UploadedPhoto> complete(@PathVariable Long photoId,
                                                                 @Valid @RequestBody UploadCompleteRequest request,
                                                                 @AuthenticationPrincipal AuthenticatedUser user) {
        return ApiResponse.ok(service.complete(user, photoId, new OpenProjectUploadService.CompleteCommand(
                request.title(), request.description(), request.tags())));
    }

    @GetMapping("/uploads/{photoId}")
    ApiResponse<OpenProjectUploadService.UploadedPhoto> status(@PathVariable Long photoId,
                                                               @AuthenticationPrincipal AuthenticatedUser user) {
        return ApiResponse.ok(service.status(user, photoId));
    }

    @AuditAction("修改开放项目上传图片的标签")
    @PutMapping("/uploads/{photoId}/tags")
    ApiResponse<OpenProjectUploadService.TaggedPhoto> updateTags(@PathVariable Long photoId,
                                                                 @Valid @RequestBody UploadTagsRequest request,
                                                                 @AuthenticationPrincipal AuthenticatedUser user) {
        return ApiResponse.ok(service.updateTags(user, photoId, request.tags()));
    }

    @AuditAction("向开放项目开始上传压缩包")
    @PostMapping("/projects/{projectId}/upload-batches")
    ApiResponse<BatchUploadService.BatchTicket> createBatch(@PathVariable Long projectId,
                                                            @Valid @RequestBody UploadBatchRequest request,
                                                            @AuthenticationPrincipal AuthenticatedUser user) {
        return ApiResponse.ok(service.createZipTicket(user, projectId,
                new OpenProjectUploadService.ZipCommand(request.archiveFileName(), request.archiveSize(),
                        request.publicPhoto())));
    }

    @AuditAction("向开放项目传完压缩包")
    @PostMapping("/upload-batches/{batchId}/complete")
    ApiResponse<OpenProjectUploadService.OwnBatch> completeBatch(@PathVariable String batchId,
                                                                 @AuthenticationPrincipal AuthenticatedUser user) {
        return ApiResponse.ok(service.completeZip(user, batchId));
    }

    @GetMapping("/upload-batches/{batchId}")
    ApiResponse<OpenProjectUploadService.OwnBatch> batch(@PathVariable String batchId,
                                                         @AuthenticationPrincipal AuthenticatedUser user) {
        return ApiResponse.ok(service.batchStatus(user, batchId));
    }

    @AuditAction("向开放项目整理压缩包图片")
    @PostMapping("/upload-batches/{batchId}/finish")
    ApiResponse<OpenProjectUploadService.OwnBatch> finishBatch(@PathVariable String batchId,
                                                               @Valid @RequestBody UploadBatchFinishRequest request,
                                                               @AuthenticationPrincipal AuthenticatedUser user) {
        return ApiResponse.ok(service.finishZip(user, batchId, request.takenAt(), request.tags(),
                ItemTagsRequest.toMap(request.itemTags()), request.publicPhoto()));
    }

    @AuditAction("在开放项目申报工时")
    @PostMapping("/projects/{projectId}/worklogs")
    ApiResponse<OpenProjectUploadService.OwnWorklog> declareWorklog(@PathVariable Long projectId,
                                                                    @Valid @RequestBody WorklogDeclarationRequest request,
                                                                    @AuthenticationPrincipal AuthenticatedUser user) {
        return ApiResponse.ok(service.declareWorklog(user, projectId, new OpenProjectUploadService.WorklogDeclaration(
                request.workDate(), request.shootingMinutes(), request.retouchingMinutes(), request.remark())));
    }

    @GetMapping("/worklogs")
    ApiResponse<List<OpenProjectUploadService.OwnWorklog>> worklogs(
            @RequestParam(required = false) Long projectId,
            @AuthenticationPrincipal AuthenticatedUser user) {
        return ApiResponse.ok(service.worklogs(user, projectId));
    }

    record StudentIdRequest(@NotBlank @Size(max = 128) String studentId) {}

    record UploadTicketRequest(@NotBlank @Size(max = 255) String fileName,
                               @NotBlank @Size(max = 100) String contentType,
                               @Min(1) long size,
                               @NotBlank @Pattern(regexp = "[0-9a-fA-F]{64}",
                                       message = "SHA-256 必须是 64 位十六进制") String sha256,
                               LocalDateTime takenAt,
                               Boolean publicPhoto) {}

    record UploadCompleteRequest(@Size(max = 200) String title, @Size(max = 500) String description,
                                 @Size(max = PhotoTags.MAX_TAGS) List<@Size(max = 100) String> tags) {}

    record UploadTagsRequest(@NotNull @Size(max = PhotoTags.MAX_TAGS) List<@Size(max = 100) String> tags) {}

    record UploadBatchRequest(@NotBlank @Size(max = 255) String archiveFileName,
                              @NotNull @Min(1) Long archiveSize,
                              Boolean publicPhoto) {}

    record UploadBatchFinishRequest(LocalDateTime takenAt,
                                    @Size(max = PhotoTags.MAX_TAGS) List<@Size(max = 100) String> tags,
                                    @Size(max = 1000) List<@Valid ItemTagsRequest> itemTags,
                                    Boolean publicPhoto) {}

    record WorklogDeclarationRequest(@NotNull @PastOrPresent LocalDate workDate,
                                     @Min(0) @Max(1440) int shootingMinutes,
                                     @Min(0) @Max(1440) int retouchingMinutes,
                                     @Size(max = 1000) String remark) {}

    /**
     * 为开放项目上传的请求 / 响应 record（含兼容重载构造器及审计详情序列化）补齐 GraalVM Native Image
     * 反射提示，确保 Jackson 反序列化可选 {@code publicPhoto} 字段与序列化响应在原生镜像下与 JVM 一致。
     */
    static final class Hints implements RuntimeHintsRegistrar {
        @Override
        public void registerHints(RuntimeHints hints, ClassLoader classLoader) {
            for (Class<?> type : new Class<?>[]{
                    StudentIdRequest.class,
                    UploadTicketRequest.class,
                    UploadCompleteRequest.class,
                    UploadTagsRequest.class,
                    UploadBatchRequest.class,
                    UploadBatchFinishRequest.class,
                    ItemTagsRequest.class,
                    WorklogDeclarationRequest.class,
                    OpenProjectUploadService.Me.class,
                    OpenProjectUploadService.OpenProject.class,
                    OpenProjectUploadService.ProjectTags.class,
                    OpenProjectUploadService.UploadTicket.class,
                    OpenProjectUploadService.UploadedPhoto.class,
                    OpenProjectUploadService.TaggedPhoto.class,
                    OpenProjectUploadService.OwnPhoto.class,
                    OpenProjectUploadService.OwnBatch.class,
                    OpenProjectUploadService.OwnBatchItem.class,
                    OpenProjectUploadService.OwnWorklog.class
            }) {
                hints.reflection().registerType(type,
                        MemberCategory.INVOKE_DECLARED_CONSTRUCTORS,
                        MemberCategory.INVOKE_DECLARED_METHODS,
                        MemberCategory.ACCESS_DECLARED_FIELDS);
            }
        }
    }
}
