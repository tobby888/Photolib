package cn.photolib.openupload;

import cn.photolib.audit.AuditAction;
import cn.photolib.auth.AuthenticatedUser;
import cn.photolib.common.api.ApiResponse;
import cn.photolib.photo.model.PhotoStatus;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import lombok.RequiredArgsConstructor;
import org.springframework.aot.hint.annotation.RegisterReflectionForBinding;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDateTime;
import java.util.List;

/** 只向受信任的 FTP 服务提供上传所需的选题和状态，不下发用户令牌、预览或下载地址。 */
@RestController
@RequestMapping("/ftp")
@RequiredArgsConstructor
@PreAuthorize("hasAuthority('FTP_INGEST')")
@RegisterReflectionForBinding({FtpUploadController.Project.class, FtpUploadController.TicketRequest.class,
        FtpUploadController.UploadState.class})
public class FtpUploadController {
    private final OpenProjectUploadService service;

    @GetMapping("/projects")
    ApiResponse<List<Project>> projects(@AuthenticationPrincipal AuthenticatedUser user) {
        return ApiResponse.ok(service.projects(user).stream()
                .map(p -> new Project(p.id(), p.title(), p.publicPhotosOnly())).toList());
    }

    @AuditAction("签发相机上传票据")
    @PostMapping("/projects/{projectId}/tickets")
    ApiResponse<OpenProjectUploadService.UploadTicket> ticket(@AuthenticationPrincipal AuthenticatedUser user,
                                                              @PathVariable Long projectId,
                                                              @Valid @RequestBody TicketRequest request) {
        return ApiResponse.ok(service.createCameraTicket(user, projectId, request.fileName(),
                request.size(), request.sha256(), request.takenAt()));
    }

    @AuditAction("提交相机照片")
    @PostMapping("/photos/{photoId}/complete")
    ApiResponse<UploadState> complete(@AuthenticationPrincipal AuthenticatedUser user, @PathVariable Long photoId) {
        return ApiResponse.ok(UploadState.of(service.completeCameraUpload(user, photoId)));
    }

    @GetMapping("/photos/{photoId}")
    ApiResponse<UploadState> status(@AuthenticationPrincipal AuthenticatedUser user, @PathVariable Long photoId) {
        return ApiResponse.ok(UploadState.of(service.status(user, photoId)));
    }

    record Project(Long id, String title, boolean publicPhotosOnly) {}

    record TicketRequest(@NotBlank @Size(max = 255) String fileName, @Min(1) long size,
                         @NotBlank @Pattern(regexp = "[0-9a-fA-F]{64}") String sha256,
                         LocalDateTime takenAt) {}

    record UploadState(Long id, PhotoStatus status, String failureReason) {
        static UploadState of(OpenProjectUploadService.UploadedPhoto photo) {
            return new UploadState(photo.photoId(), photo.status(), photo.failureReason());
        }
    }
}
