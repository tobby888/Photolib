package cn.photolib.behavior;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Predicate;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 黑盒 HTTP 客户端：只通过公开接口和被测进程交互，JAR 与原生可执行文件走完全相同的请求。
 */
final class Api {
    static final JsonMapper JSON = JsonMapper.builder().build();

    private final HttpClient http = HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(Duration.ofSeconds(5))
            .followRedirects(HttpClient.Redirect.NEVER)
            .build();
    private final String origin;

    Api(int port) {
        this.origin = "http://127.0.0.1:" + port;
    }

    String origin() {
        return origin;
    }

    /** {@code /api/v1} 下的接口路径。 */
    URI api(String path) {
        return URI.create(origin + "/api/v1" + path);
    }

    /** 站点根路径（前端页面、静态资源），或者服务端返回的绝对地址（签名上传 / 下载链接）。 */
    URI site(String pathOrUrl) {
        return URI.create(pathOrUrl.startsWith("http") ? pathOrUrl : origin + pathOrUrl);
    }

    Response call(String method, String path, String token, Object body) {
        return send(method, api(path), token, body, null);
    }

    /** 调用接口并断言 2xx，返回 {@code ApiResponse.data}。 */
    JsonNode ok(String method, String path, String token, Object body) {
        Response response = call(method, path, token, body);
        assertThat(response.status())
                .as("%s %s 应成功，实际 HTTP %d：%s", method, path, response.status(), response.text())
                .isBetween(200, 299);
        return response.data();
    }

    JsonNode get(String path, String token) {
        return ok("GET", path, token, null);
    }

    JsonNode post(String path, String token, Object body) {
        return ok("POST", path, token, body);
    }

    JsonNode put(String path, String token, Object body) {
        return ok("PUT", path, token, body);
    }

    int status(String method, String path, String token, Object body) {
        return call(method, path, token, body).status();
    }

    Response fetch(String pathOrUrl) {
        return send("GET", site(pathOrUrl), null, null, null);
    }

    Response fetch(String pathOrUrl, String token) {
        return send("GET", site(pathOrUrl), token, null, null);
    }

    Response upload(String url, byte[] content, String contentType) {
        return send("PUT", site(url), null, content, contentType);
    }

    Response send(String method, URI uri, String token, Object body, String contentType) {
        HttpRequest.Builder request = HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(60));
        if (token != null && !token.isBlank()) request.header("Authorization", "Bearer " + token);
        HttpRequest.BodyPublisher publisher;
        if (body == null) {
            publisher = HttpRequest.BodyPublishers.noBody();
        } else if (body instanceof byte[] bytes) {
            publisher = HttpRequest.BodyPublishers.ofByteArray(bytes);
            request.header("Content-Type", contentType == null ? "application/octet-stream" : contentType);
        } else {
            publisher = HttpRequest.BodyPublishers.ofByteArray(JSON.writeValueAsBytes(body));
            request.header("Content-Type", "application/json; charset=utf-8");
        }
        request.method(method, publisher);
        try {
            HttpResponse<byte[]> response = http.send(request.build(), HttpResponse.BodyHandlers.ofByteArray());
            return new Response(response.statusCode(), response.headers(), response.body());
        } catch (IOException ex) {
            throw new IllegalStateException(method + " " + uri + " 请求失败", ex);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(method + " " + uri + " 被中断", ex);
        }
    }

    static Map<String, Object> body(Object... keyValues) {
        Map<String, Object> map = new LinkedHashMap<>();
        for (int i = 0; i < keyValues.length; i += 2) {
            map.put((String) keyValues[i], keyValues[i + 1]);
        }
        return map;
    }

    static JsonNode waitUntil(Supplier<JsonNode> action, Predicate<JsonNode> done, Duration timeout) {
        long deadline = System.nanoTime() + timeout.toNanos();
        JsonNode last = action.get();
        while (!done.test(last) && System.nanoTime() < deadline) {
            try {
                Thread.sleep(300);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                break;
            }
            last = action.get();
        }
        return last;
    }

    record Response(int status, HttpHeaders headers, byte[] body) {
        String text() {
            return new String(body, StandardCharsets.UTF_8);
        }

        JsonNode json() {
            return JSON.readTree(body);
        }

        JsonNode data() {
            return body.length == 0 ? JSON.missingNode() : json().path("data");
        }

        String header(String name) {
            return headers.firstValue(name).orElse("");
        }
    }
}
