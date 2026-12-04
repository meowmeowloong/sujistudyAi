package com.sujistudy.ilearn;

import javax.net.ssl.SSLSession;
import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;

/** Range 下载测试用的假响应构造与打桩工具。 */
final class IlearnTestHttp {

    private IlearnTestHttp() {
    }

    /** 解析请求头 Range: bytes=start-end，非 Range 请求返回 null。 */
    static ByteRange range(HttpRequest request) {
        String header = request.headers().firstValue("Range").orElse("");
        if (!header.startsWith("bytes=")) {
            return null;
        }
        String spec = header.substring("bytes=".length()).strip();
        int dash = spec.indexOf('-');
        if (dash <= 0) {
            return null;
        }
        try {
            return new ByteRange(Long.parseLong(spec.substring(0, dash).strip()),
                    Long.parseLong(spec.substring(dash + 1).strip()));
        } catch (NumberFormatException exception) {
            return null;
        }
    }

    static HttpResponse<String> text(URI uri, int status, Map<String, List<String>> headers, String body) {
        return new FakeResponse<>(status, headers, body, uri);
    }

    static HttpResponse<InputStream> stream(URI uri, int status, Map<String, List<String>> headers, byte[] body) {
        return new FakeResponse<>(status, headers, new ByteArrayInputStream(body), uri);
    }

    /** 标准 206 分段响应，正文取自 full 的 [start, end]。 */
    static HttpResponse<InputStream> partial(URI uri, byte[] full, long start, long end, long total) {
        byte[] body = Arrays.copyOfRange(full, (int) start, (int) end + 1);
        return partialBody(uri, body, start, end, total);
    }

    static HttpResponse<InputStream> partialBody(URI uri, byte[] body, long start, long end, long total) {
        return stream(uri, 206, Map.of(
                "content-type", List.of("video/mp4"),
                "content-range", List.of("bytes " + start + "-" + end + "/" + total),
                "content-length", List.of(Integer.toString(body.length))), body);
    }

    /** 标准 206 分段响应，正文每次 read 最多返回 maxChunk 字节，用于验证流式进度回调。 */
    static HttpResponse<InputStream> partialChunked(URI uri, byte[] full, long start, long end, long total, int maxChunk) {
        byte[] body = Arrays.copyOfRange(full, (int) start, (int) end + 1);
        return new FakeResponse<>(206, Map.of(
                "content-type", List.of("video/mp4"),
                "content-range", List.of("bytes " + start + "-" + end + "/" + total),
                "content-length", List.of(Integer.toString(body.length))),
                new ChunkedStream(body, maxChunk), uri);
    }

    static HttpResponse<InputStream> ok(URI uri, byte[] body) {
        return stream(uri, 200, Map.of(
                "content-type", List.of("video/mp4"),
                "content-length", List.of(Integer.toString(body.length))), body);
    }

    static HttpResponse<InputStream> error(URI uri, int status) {
        return stream(uri, status, Map.of("content-length", List.of("0")), new byte[0]);
    }

    @SuppressWarnings("unchecked")
    static void stub(HttpClient client, Function<HttpRequest, HttpResponse<?>> responder) throws Exception {
        when(client.send(any(HttpRequest.class), any(HttpResponse.BodyHandler.class)))
                .thenAnswer(invocation -> responder.apply(invocation.getArgument(0)));
    }

    static InetAddress ipv4(int a, int b, int c, int d) {
        try {
            return InetAddress.getByAddress(new byte[]{(byte) a, (byte) b, (byte) c, (byte) d});
        } catch (Exception exception) {
            throw new IllegalStateException(exception);
        }
    }

    static byte[] sequentialBytes(int length) {
        byte[] data = new byte[length];
        for (int index = 0; index < length; index++) {
            data[index] = (byte) ((index * 31 + 7) & 0xff);
        }
        return data;
    }

    record ByteRange(long start, long end) {
    }

    /** 每次 read 最多吐 maxChunk 字节，模拟真实网络的分块到达。 */
    static final class ChunkedStream extends java.io.ByteArrayInputStream {

        private final int maxChunk;

        ChunkedStream(byte[] data, int maxChunk) {
            super(data);
            this.maxChunk = Math.max(1, maxChunk);
        }

        @Override
        public synchronized int read(byte[] buffer, int offset, int length) {
            return super.read(buffer, offset, Math.min(length, maxChunk));
        }
    }

    private static final class FakeResponse<T> implements HttpResponse<T> {

        private final int status;
        private final HttpHeaders headers;
        private final T body;
        private final URI uri;

        private FakeResponse(int status, Map<String, List<String>> headers, T body, URI uri) {
            this.status = status;
            Map<String, List<String>> normalized = new HashMap<>();
            headers.forEach((key, value) -> normalized.put(key.toLowerCase(Locale.ROOT), value));
            this.headers = HttpHeaders.of(normalized, (key, value) -> true);
            this.body = body;
            this.uri = uri;
        }

        @Override
        public int statusCode() {
            return status;
        }

        @Override
        public HttpRequest request() {
            return null;
        }

        @Override
        public Optional<HttpResponse<T>> previousResponse() {
            return Optional.empty();
        }

        @Override
        public HttpHeaders headers() {
            return headers;
        }

        @Override
        public T body() {
            return body;
        }

        @Override
        public Optional<SSLSession> sslSession() {
            return Optional.empty();
        }

        @Override
        public URI uri() {
            return uri;
        }

        @Override
        public HttpClient.Version version() {
            return HttpClient.Version.HTTP_1_1;
        }
    }
}
