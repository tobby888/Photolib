package cn.photolib.statistics.exportmail;

import lombok.RequiredArgsConstructor;
import org.springframework.core.io.InputStreamResource;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.nio.charset.StandardCharsets;

/**
 * 统计导出邮件中 Excel 表格的公开下载通道（凭 256 位随机令牌在有效期内直接下载）。
 */
@RestController
@RequestMapping("/public/statistics-export-mails")
@RequiredArgsConstructor
public class StatisticsExportMailPublicController {
    private final StatisticsExportMailService service;

    @GetMapping("/{token}/{fileKey}")
    ResponseEntity<InputStreamResource> download(@PathVariable String token, @PathVariable String fileKey) {
        StatisticsExportMailService.DownloadFile file = service.openDownloadByToken(token, fileKey);
        return ResponseEntity.ok()
                .contentLength(file.size())
                .contentType(MediaType.parseMediaType(file.contentType()))
                .header(HttpHeaders.CACHE_CONTROL, "private, no-store")
                .header(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition.attachment()
                        .filename(file.fileName(), StandardCharsets.UTF_8).build().toString())
                .body(new InputStreamResource(file.stream()));
    }
}
