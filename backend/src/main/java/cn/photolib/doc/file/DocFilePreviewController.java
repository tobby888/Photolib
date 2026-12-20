package cn.photolib.doc.file;

import cn.photolib.storage.ObjectStorageService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpRange;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;

@RestController
@RequiredArgsConstructor
public class DocFilePreviewController {
    private final DocFileTickets tickets;
    private final ObjectStorageService storage;

    /** 只回吐固定的三种媒体类型。允许本页嵌入 PDF，不采用上传者声明的 Content-Type。 */
    @GetMapping("/public/doc-files/previews/{ticket}")
    void preview(@PathVariable String ticket, HttpServletRequest request, HttpServletResponse response)
            throws IOException {
        content(ticket, false, request, response);
    }

    /** 分享下载也逐次检查票据，避免权限收回后原存储直链仍可使用。 */
    @GetMapping("/public/doc-files/downloads/{ticket}")
    void download(@PathVariable String ticket, HttpServletRequest request, HttpServletResponse response)
            throws IOException {
        content(ticket, true, request, response);
    }

    private void content(String ticket, boolean download, HttpServletRequest request, HttpServletResponse response)
            throws IOException {
        DocFileTickets.Content file = tickets.resolve(ticket, download);
        long size = file.size();
        long start = 0;
        long end = size - 1;
        response.setHeader(HttpHeaders.CACHE_CONTROL, "private, no-store");
        response.setHeader(HttpHeaders.ACCEPT_RANGES, "bytes");
        String range = request.getHeader(HttpHeaders.RANGE);
        if (range != null) {
            try {
                List<HttpRange> ranges = HttpRange.parseRanges(range);
                if (ranges.size() != 1) throw new IllegalArgumentException();
                start = ranges.getFirst().getRangeStart(size);
                end = ranges.getFirst().getRangeEnd(size);
                if (start > end || start < 0 || end >= size) throw new IllegalArgumentException();
            } catch (IllegalArgumentException invalid) {
                response.setStatus(HttpServletResponse.SC_REQUESTED_RANGE_NOT_SATISFIABLE);
                response.setHeader(HttpHeaders.CONTENT_RANGE, "bytes */" + size);
                return;
            }
            response.setStatus(HttpServletResponse.SC_PARTIAL_CONTENT);
            response.setHeader(HttpHeaders.CONTENT_RANGE, "bytes " + start + "-" + end + "/" + size);
        }
        response.setContentType(download ? "application/octet-stream" : DocFileTickets.previewType(file.fileName()));
        response.setHeader(HttpHeaders.CONTENT_DISPOSITION, download ? ContentDisposition.attachment()
                .filename(file.fileName(), StandardCharsets.UTF_8).build().toString() : "inline");
        response.setHeader("Cross-Origin-Embedder-Policy", "credentialless");
        response.setHeader("X-Content-Type-Options", "nosniff");
        response.setContentLengthLong(end - start + 1);
        if (!"HEAD".equals(request.getMethod())) {
            storage.copyRange(file.objectKey(), start, end, response.getOutputStream());
        }
    }
}
