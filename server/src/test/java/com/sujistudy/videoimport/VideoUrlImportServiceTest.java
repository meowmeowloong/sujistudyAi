package com.sujistudy.videoimport;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.sujistudy.auth.AuthConfigService;
import com.sujistudy.entity.Material;
import com.sujistudy.mapper.MaterialMapper;
import com.sujistudy.model.MaterialType;
import com.sujistudy.service.MaterialService;
import com.sujistudy.service.PreprocessMessage;
import com.sujistudy.service.PreprocessProducer;
import com.sujistudy.storage.StorageProvider;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.ArgumentMatchers;

import javax.net.ssl.SSLSession;
import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class VideoUrlImportServiceTest {

    private static final long USER_ID = 7L;

    private final MaterialService materialService = mock(MaterialService.class);
    private final MaterialMapper materialMapper = mock(MaterialMapper.class);
    private final StorageProvider storageProvider = mock(StorageProvider.class);
    private final PreprocessProducer preprocessProducer = mock(PreprocessProducer.class);
    private final AuthConfigService authConfigService = mock(AuthConfigService.class);
    private final HttpClient httpClient = mock(HttpClient.class);

    private final InetAddress publicAddress = address(93, 184, 216, 34);

    @BeforeEach
    void setUp() {
        TableInfoHelper.initTableInfo(new MapperBuilderAssistant(new MybatisConfiguration(), "test"), Material.class);
        when(authConfigService.config()).thenReturn(config("local"));
    }

    @Test
    void cloudModeIsRejectedBeforeNetworkAccess() {
        when(authConfigService.config()).thenReturn(config("cloud"));
        VideoUrlImportService service = service(host -> new InetAddress[]{publicAddress});

        assertThatThrownBy(() -> service.importVideo("https://video.jlu.edu.cn/a.mp4", null, USER_ID))
                .isInstanceOf(VideoImportUnsupportedException.class)
                .hasMessageContaining("仅本地版");

        verifyNoInteractions(httpClient, materialService, storageProvider, preprocessProducer);
    }

    @Test
    void rejectsHttpUrl() {
        VideoUrlImportService service = service(host -> new InetAddress[]{publicAddress});

        assertThatThrownBy(() -> service.importVideo("http://video.jlu.edu.cn/a.mp4", null, USER_ID))
                .isInstanceOf(VideoImportException.class)
                .hasMessageContaining("https");

        verifyNoInteractions(httpClient);
    }

    @Test
    void rejectsHostOutsideWhitelist() {
        VideoUrlImportService service = service(host -> new InetAddress[]{publicAddress});

        assertThatThrownBy(() -> service.importVideo("https://example.com/a.mp4", null, USER_ID))
                .isInstanceOf(VideoImportException.class)
                .hasMessageContaining("jlu.edu.cn");

        verifyNoInteractions(httpClient);
    }

    @Test
    void rejectsPrivateAddress() {
        VideoUrlImportService service = service(host -> new InetAddress[]{address(10, 1, 2, 3)});

        assertThatThrownBy(() -> service.importVideo("https://video.jlu.edu.cn/a.mp4", null, USER_ID))
                .isInstanceOf(VideoImportException.class)
                .hasMessageContaining("内网");

        verifyNoInteractions(httpClient);
    }

    @Test
    void rejectsRedirectToPrivateAddress() throws Exception {
        when(httpClient.send(any(HttpRequest.class), ArgumentMatchers.<HttpResponse.BodyHandler<InputStream>>any()))
                .thenReturn(response(302, uri("https://video.jlu.edu.cn/page"), Map.of("location", "https://private.jlu.edu.cn/a.mp4"), new byte[0]));
        VideoUrlImportService service = service(host -> "private.jlu.edu.cn".equals(host)
                ? new InetAddress[]{address(192, 168, 1, 10)}
                : new InetAddress[]{publicAddress});

        assertThatThrownBy(() -> service.importVideo("https://video.jlu.edu.cn/page", null, USER_ID))
                .isInstanceOf(VideoImportException.class)
                .hasMessageContaining("内网");

        verify(httpClient, times(1)).send(any(HttpRequest.class), any());
    }

    @Test
    void parsesHtmlAndPrefersDirectMp4ThenStoresAndEnqueues() throws Exception {
        String html = """
                <html><head><title>高等数学 第一讲</title></head>
                <body><video controls>
                  <source src="/files/lecture.m3u8" type="application/x-mpegURL">
                  <source src="/files/lecture.mp4" type="video/mp4">
                </video></body></html>
                """;
        byte[] video = new byte[]{1, 2, 3, 4, 5};
        when(httpClient.send(any(HttpRequest.class), ArgumentMatchers.<HttpResponse.BodyHandler<InputStream>>any()))
                .thenReturn(response(200, uri("https://video.jlu.edu.cn/page"),
                        Map.of("content-type", "text/html; charset=utf-8"),
                        html.getBytes(StandardCharsets.UTF_8)))
                .thenReturn(response(200, uri("https://video.jlu.edu.cn/files/lecture.mp4"),
                        Map.of("content-type", "video/mp4"), video));

        Material created = new Material();
        created.setId(42L);
        created.setMaterialType(MaterialType.VIDEO);
        when(materialService.create("VIDEO", "高等数学 第一讲", USER_ID)).thenReturn(created);
        var stored = new java.util.concurrent.atomic.AtomicReference<byte[]>();
        org.mockito.Mockito.doAnswer(call -> {
            stored.set(call.getArgument(1, InputStream.class).readAllBytes());
            return null;
        }).when(storageProvider).putObject(any(), any(), eq(5L), eq("video/mp4"));

        Material result = service(host -> new InetAddress[]{publicAddress})
                .importVideo("https://video.jlu.edu.cn/page", null, USER_ID);

        ArgumentCaptor<HttpRequest> requests = ArgumentCaptor.forClass(HttpRequest.class);
        verify(httpClient, times(2)).send(requests.capture(), any());
        assertThat(requests.getAllValues().get(1).uri().toString())
                .isEqualTo("https://video.jlu.edu.cn/files/lecture.mp4");

        ArgumentCaptor<String> key = ArgumentCaptor.forClass(String.class);
        verify(storageProvider).putObject(key.capture(), any(), eq(5L), eq("video/mp4"));
        assertThat(key.getValue()).startsWith("materials/import/").endsWith(".mp4");
        assertThat(stored.get()).isEqualTo(video);

        verify(materialService).create("VIDEO", "高等数学 第一讲", USER_ID);
        verify(preprocessProducer).publish(new PreprocessMessage(42L));
        assertThat(result.getId()).isEqualTo(42L);
        assertThat(result.getStatus()).isEqualTo("PROCESSING");
        assertThat(result.getObjectKey()).startsWith("materials/import/");
    }

    @Test
    void htmlWithoutMediaReturnsReadableError() throws Exception {
        String html = "<html><head><title>统一身份认证</title></head><body>请先登录</body></html>";
        when(httpClient.send(any(HttpRequest.class), ArgumentMatchers.<HttpResponse.BodyHandler<InputStream>>any()))
                .thenReturn(response(200, uri("https://video.jlu.edu.cn/login"),
                        Map.of("content-type", "text/html"), html.getBytes(StandardCharsets.UTF_8)));

        assertThatThrownBy(() -> service(host -> new InetAddress[]{publicAddress})
                .importVideo("https://video.jlu.edu.cn/login", null, USER_ID))
                .isInstanceOf(VideoImportException.class)
                .hasMessageContaining("本地下载");

        verify(storageProvider, never()).putObject(any(), any(), anyLong(), any());
        verifyNoInteractions(preprocessProducer);
    }

    private VideoUrlImportService service(HostAddressResolver resolver) {
        return new VideoUrlImportService(materialService, materialMapper, storageProvider, preprocessProducer,
                authConfigService, httpClient, "jlu.edu.cn", "ffmpeg", resolver);
    }

    private static AuthConfigService.Config config(String mode) {
        return new AuthConfigService.Config(mode, "open", List.of("jlu.edu.cn"), true);
    }

    private static InetAddress address(int first, int second, int third, int fourth) {
        try {
            return InetAddress.getByAddress(new byte[]{(byte) first, (byte) second, (byte) third, (byte) fourth});
        } catch (Exception exception) {
            throw new IllegalStateException(exception);
        }
    }

    private static URI uri(String value) {
        return URI.create(value);
    }

    private static HttpResponse<InputStream> response(int status, URI uri, Map<String, String> headers, byte[] body) {
        return new FakeResponse(status, headers, new ByteArrayInputStream(body), uri);
    }

    private static final class FakeResponse implements HttpResponse<InputStream> {

        private final int status;
        private final HttpHeaders headers;
        private final InputStream body;
        private final URI uri;

        private FakeResponse(int status, Map<String, String> headers, InputStream body, URI uri) {
            this.status = status;
            Map<String, List<String>> values = new HashMap<>();
            headers.forEach((name, value) -> values.put(name.toLowerCase(Locale.ROOT), List.of(value)));
            this.headers = HttpHeaders.of(values, (name, value) -> true);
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
        public Optional<HttpResponse<InputStream>> previousResponse() {
            return Optional.empty();
        }

        @Override
        public HttpHeaders headers() {
            return headers;
        }

        @Override
        public InputStream body() {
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
