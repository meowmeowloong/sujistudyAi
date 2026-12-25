package com.sujistudy.videoimport;

import com.sujistudy.auth.AuthConfigService;
import com.sujistudy.entity.Material;
import com.sujistudy.mapper.MaterialMapper;
import com.sujistudy.service.MaterialService;
import com.sujistudy.service.FfmpegBinaryResolver;
import com.sujistudy.service.PreprocessMessage;
import com.sujistudy.service.PreprocessProducer;
import com.sujistudy.service.TaskQueueGateway;
import com.sujistudy.storage.StorageProvider;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Service;
import org.springframework.util.FileSystemUtils;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.URLDecoder;
import java.net.UnknownHostException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@Service
public class VideoUrlImportService {

    private static final Logger LOGGER = LoggerFactory.getLogger(VideoUrlImportService.class);
    private static final long MAX_VIDEO_BYTES = 4L * 1024 * 1024 * 1024;
    private static final int MAX_HTML_BYTES = 2 * 1024 * 1024;
    private static final int MAX_REDIRECTS = 5;
    private static final int MAX_NESTED_PAGES = 2;
    private static final int MAX_TITLE_CODE_POINTS = 200;
    private static final String DEFAULT_HOSTS = "jlu.edu.cn";
    private static final Pattern SOURCE_ATTRIBUTE = Pattern.compile(
            "(?is)<(?:video|source)\\b[^>]*?\\bsrc\\s*=\\s*(?:\"([^\"]*)\"|'([^']*)'|([^\\s>]+))");
    private static final Pattern MEDIA_URL = Pattern.compile(
            "(?is)(?:https?:)?//[^\"'\\s<>]+?\\.(?:mp4|m3u8)(?:\\?[^\"'\\s<>]*)?");
    private static final Pattern TITLE = Pattern.compile("(?is)<title[^>]*>(.*?)</title>");

    private final MaterialService materialService;
    private final MaterialMapper materialMapper;
    private final StorageProvider storageProvider;
    private TaskQueueGateway taskQueueGateway;
    private final AuthConfigService authConfigService;
    private final HttpClient httpClient;
    private final List<String> allowedHosts;
    private final String ffmpeg;
    private final HostAddressResolver resolver;
    private FfmpegBinaryResolver binaryResolver;

    @Autowired
    public VideoUrlImportService(MaterialService materialService, MaterialMapper materialMapper,
                                 StorageProvider storageProvider, @Nullable PreprocessProducer preprocessProducer,
                                 AuthConfigService authConfigService,
                                 @Value("${SUJISTUDY_VIDEO_IMPORT_HOSTS:jlu.edu.cn}") String hosts,
                                 @Value("${SUJISTUDY_FFMPEG_PATH:ffmpeg}") String ffmpeg) {
        this(materialService, materialMapper, storageProvider, preprocessProducer, authConfigService,
                HttpClient.newBuilder()
                        .followRedirects(HttpClient.Redirect.NEVER)
                        .connectTimeout(Duration.ofSeconds(10))
                        .build(),
                hosts, ffmpeg, InetAddress::getAllByName);
    }

    VideoUrlImportService(MaterialService materialService, MaterialMapper materialMapper,
                          StorageProvider storageProvider, PreprocessProducer preprocessProducer,
                          AuthConfigService authConfigService, HttpClient httpClient, String hosts,
                          String ffmpeg, HostAddressResolver resolver) {
        this.materialService = materialService;
        this.materialMapper = materialMapper;
        this.storageProvider = storageProvider;
        this.taskQueueGateway = preprocessProducer == null ? null : TaskQueueGateway.preprocessOnly(preprocessProducer);
        this.authConfigService = authConfigService;
        this.httpClient = httpClient;
        this.allowedHosts = parseHosts(hosts);
        this.ffmpeg = ffmpeg.isBlank() ? "ffmpeg" : ffmpeg;
        this.resolver = resolver;
    }

    @Autowired(required = false)
    public void setTaskQueueGateway(TaskQueueGateway taskQueueGateway) {
        if (taskQueueGateway != null) {
            this.taskQueueGateway = taskQueueGateway;
        }
    }

    @Autowired(required = false)
    public void setFfmpegBinaryResolver(FfmpegBinaryResolver binaryResolver) {
        this.binaryResolver = binaryResolver;
    }

    public Material importVideo(String url, String title, Long userId) {
        String deployMode = authConfigService.config().deployMode();
        if (!"local".equals(deployMode) && !"desktop".equals(deployMode)) {
            throw new VideoImportUnsupportedException("仅本地版支持从吉大平台链接导入");
        }
        URI source = parseUrl(url);
        Path workDir = null;
        try {
            workDir = Files.createTempDirectory("sujistudy-video-import-");
            Downloaded downloaded = download(source, workDir, 0);
            long size = Files.size(downloaded.file());
            if (size <= 0) {
                throw new VideoImportException("下载的视频为空，请确认链接指向有效视频");
            }
            if (size > MAX_VIDEO_BYTES) {
                throw new VideoImportException("视频超过 4GB 上限，无法导入");
            }

            String objectKey = "materials/import/" + UUID.randomUUID() + ".mp4";
            try (InputStream in = Files.newInputStream(downloaded.file())) {
                storageProvider.putObject(objectKey, in, size, "video/mp4");
            }

            String materialTitle = chooseTitle(title, downloaded.title(), downloaded.mediaUri(), source);
            Material material = materialService.create("VIDEO", materialTitle, userId);
            material.setObjectKey(objectKey);
            material.setStatus("PROCESSING");
            material.setPreprocessStage(null);
            material.setPreprocessError(null);
            material.setPreprocessAttempt(0);
            materialMapper.updateById(material);

            try {
                if (taskQueueGateway == null) {
                    throw new IllegalStateException("预处理任务队列未初始化");
                }
                taskQueueGateway.enqueuePreprocess(material.getId());
            } catch (RuntimeException exception) {
                LOGGER.error("导入视频材料 {} 预处理入队失败", material.getId(), exception);
                material.setStatus("FAILED");
                material.setPreprocessError("预处理入队失败，请重试");
                materialMapper.updateById(material);
            }
            return material;
        } catch (IOException exception) {
            throw new VideoImportException("下载视频失败，请确认链接可公开访问，或先在本地下载后再上传", exception);
        } finally {
            deleteQuietly(workDir);
        }
    }

    private Downloaded download(URI uri, Path workDir, int depth) {
        if (depth > MAX_NESTED_PAGES) {
            throw new VideoImportException("页面嵌套层级过深，未找到可下载的视频地址");
        }
        HttpResponse<InputStream> response = get(uri);
        try (InputStream raw = response.body(); BufferedInputStream in = new BufferedInputStream(raw)) {
            URI finalUri = response.uri();
            String contentType = contentType(response);
            byte[] prefix = peek(in);
            if (isHtml(contentType, prefix)) {
                String html = readLimited(in, MAX_HTML_BYTES);
                String pageTitle = extractTitle(html);
                URI mediaUri = chooseMedia(html, finalUri);
                Downloaded nested = download(mediaUri, workDir, depth + 1);
                String title = pageTitle == null || pageTitle.isBlank() ? nested.title() : pageTitle;
                return new Downloaded(nested.file(), title, nested.mediaUri());
            }
            if (isHls(contentType, finalUri, prefix)) {
                Path output = workDir.resolve("hls.mp4");
                mergeHls(finalUri, output);
                return new Downloaded(output, null, finalUri);
            }
            Path file = workDir.resolve("video.mp4");
            copyLimited(in, file);
            return new Downloaded(file, null, finalUri);
        } catch (IOException exception) {
            throw new VideoImportException("下载视频失败，请确认链接可公开访问，或先在本地下载后再上传", exception);
        }
    }

    private HttpResponse<InputStream> get(URI uri) {
        URI current = uri;
        for (int hop = 0; hop <= MAX_REDIRECTS; hop += 1) {
            validateRemote(current);
            HttpRequest request = HttpRequest.newBuilder(current)
                    .timeout(Duration.ofSeconds(60))
                    .header("Accept", "*/*")
                    .header("User-Agent", "Mozilla/5.0 (compatible; SujistudyLocalImport)")
                    .GET()
                    .build();
            HttpResponse<InputStream> response;
            try {
                response = httpClient.send(request, HttpResponse.BodyHandlers.ofInputStream());
            } catch (IOException exception) {
                throw new VideoImportException("下载视频失败，请确认链接可公开访问，或先在本地下载后再上传", exception);
            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
                throw new VideoImportException("下载视频被中断，请重试");
            }

            int status = response.statusCode();
            if (status >= 300 && status < 400) {
                String location = response.headers().firstValue("location").orElse(null);
                closeQuietly(response);
                if (location == null || location.isBlank()) {
                    throw new VideoImportException("视频链接重定向缺少目标地址");
                }
                current = current.resolve(location);
                continue;
            }
            if (status == 401 || status == 403) {
                closeQuietly(response);
                throw new VideoImportException("该页面需要登录才能访问，请先在本地下载视频后再上传");
            }
            if (status == 404 || status == 410) {
                closeQuietly(response);
                throw new VideoImportException("视频地址不存在或已失效，请检查链接");
            }
            if (status < 200 || status >= 300) {
                closeQuietly(response);
                throw new VideoImportException("下载视频失败（HTTP " + status + "），请先在本地下载视频后再上传");
            }
            long contentLength = contentLength(response);
            if (contentLength > MAX_VIDEO_BYTES) {
                closeQuietly(response);
                throw new VideoImportException("视频超过 4GB 上限，无法导入");
            }
            return response;
        }
        throw new VideoImportException("视频链接重定向次数过多");
    }

    private void validateRemote(URI uri) {
        if (uri == null || !"https".equalsIgnoreCase(uri.getScheme())) {
            throw new VideoImportException("视频链接必须使用 https");
        }
        if (uri.getUserInfo() != null) {
            throw new VideoImportException("视频链接不能包含账号信息");
        }
        String host = uri.getHost();
        if (host == null || host.isBlank()) {
            throw new VideoImportException("视频链接缺少有效主机名");
        }
        String normalized = host.toLowerCase(Locale.ROOT);
        if (normalized.endsWith(".")) {
            normalized = normalized.substring(0, normalized.length() - 1);
        }
        if (!isAllowedHost(normalized)) {
            throw new VideoImportException("视频链接仅支持 " + String.join("、", allowedHosts) + " 域名");
        }
        InetAddress[] addresses;
        try {
            addresses = resolver.resolve(normalized);
        } catch (UnknownHostException exception) {
            throw new VideoImportException("视频链接域名解析失败：" + normalized);
        }
        if (addresses == null || addresses.length == 0) {
            throw new VideoImportException("视频链接域名解析失败：" + normalized);
        }
        for (InetAddress address : addresses) {
            if (isBlockedAddress(address)) {
                throw new VideoImportException("视频链接指向内网或保留地址，已拒绝访问");
            }
        }
    }

    private URI parseUrl(String url) {
        if (url == null || url.isBlank()) {
            throw new VideoImportException("请填写视频链接");
        }
        URI uri;
        try {
            uri = new URI(url.strip());
        } catch (URISyntaxException exception) {
            throw new VideoImportException("视频链接格式无效");
        }
        validateRemote(uri);
        return uri;
    }

    private boolean isAllowedHost(String host) {
        for (String allowed : allowedHosts) {
            if (host.equals(allowed) || host.endsWith("." + allowed)) {
                return true;
            }
        }
        return false;
    }

    private static boolean isBlockedAddress(InetAddress address) {
        if (address.isAnyLocalAddress() || address.isLoopbackAddress() || address.isLinkLocalAddress()
                || address.isSiteLocalAddress() || address.isMulticastAddress()) {
            return true;
        }
        byte[] bytes = address.getAddress();
        // IPv6 唯一本地地址 fc00::/7。
        return address instanceof java.net.Inet6Address && bytes.length == 16 && (bytes[0] & 0xfe) == 0xfc;
    }

    private URI chooseMedia(String html, URI baseUri) {
        List<URI> direct = new ArrayList<>();
        List<URI> playlists = new ArrayList<>();
        Matcher sources = SOURCE_ATTRIBUTE.matcher(html);
        while (sources.find()) {
            String value = firstNonNull(sources.group(1), sources.group(2), sources.group(3));
            addCandidate(baseUri, value, direct, playlists);
        }
        Matcher media = MEDIA_URL.matcher(html);
        while (media.find()) {
            addCandidate(baseUri, media.group(), direct, playlists);
        }
        if (!direct.isEmpty()) {
            return direct.get(0);
        }
        if (!playlists.isEmpty()) {
            return playlists.get(0);
        }
        throw new VideoImportException("未在页面中找到视频地址，页面可能需要登录，请先在本地下载视频后再上传");
    }

    private void addCandidate(URI baseUri, String value, List<URI> direct, List<URI> playlists) {
        if (value == null || value.isBlank() || value.startsWith("javascript:") || value.startsWith("data:")) {
            return;
        }
        URI candidate;
        try {
            candidate = baseUri.resolve(value.strip());
        } catch (IllegalArgumentException exception) {
            return;
        }
        if (!"https".equalsIgnoreCase(candidate.getScheme()) || candidate.getHost() == null
                || !isAllowedHost(candidate.getHost().toLowerCase(Locale.ROOT))) {
            return;
        }
        String path = candidate.getPath() == null ? "" : candidate.getPath().toLowerCase(Locale.ROOT);
        if (path.endsWith(".m3u8")) {
            playlists.add(candidate);
        } else {
            direct.add(candidate);
        }
    }

    private static String firstNonNull(String... values) {
        for (String value : values) {
            if (value != null) {
                return value;
            }
        }
        return null;
    }

    private void mergeHls(URI uri, Path output) {
        Path stdout = null;
        Path stderr = null;
        Process process = null;
        try {
            stdout = Files.createTempFile("sujistudy-hls-", ".out");
            stderr = Files.createTempFile("sujistudy-hls-", ".err");
            process = new ProcessBuilder(List.of(ffmpegCommand(), "-y", "-nostdin", "-v", "error",
                    "-protocol_whitelist", "file,http,https,tcp,tls",
                    "-i", uri.toString(), "-c", "copy", "-bsf:a", "aac_adtstoasc", output.toString()))
                    .redirectOutput(stdout.toFile())
                    .redirectError(stderr.toFile())
                    .start();
            process.getOutputStream().close();
            if (!process.waitFor(30, TimeUnit.MINUTES)) {
                throw new VideoImportException("hls 视频合并超时，请先在本地下载视频后再上传");
            }
            if (process.exitValue() != 0) {
                String message = Files.readString(stderr, StandardCharsets.UTF_8).strip();
                throw new VideoImportException("hls 视频合并失败：" + summarize(message));
            }
        } catch (IOException exception) {
            throw new VideoImportException("无法执行 ffmpeg 合并 hls：" + exception.getMessage(), exception);
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new VideoImportException("hls 视频合并被中断，请重试");
        } finally {
            if (process != null && process.isAlive()) {
                process.destroyForcibly();
            }
            deleteQuietlyFile(stdout);
            deleteQuietlyFile(stderr);
        }
    }

    private String ffmpegCommand() {
        return binaryResolver != null ? binaryResolver.resolveFfmpeg() : ffmpeg;
    }

    private static String summarize(String message) {
        if (message == null || message.isBlank()) {
            return "ffmpeg 没有输出错误信息";
        }
        return message.length() <= 500 ? message : message.substring(message.length() - 500);
    }

    private static byte[] peek(BufferedInputStream in) throws IOException {
        in.mark(4096);
        byte[] prefix = in.readNBytes(2048);
        in.reset();
        return prefix;
    }

    private static boolean isHtml(String contentType, byte[] prefix) {
        if (contentType.contains("text/html") || contentType.contains("application/xhtml")) {
            return true;
        }
        String head = new String(prefix, StandardCharsets.ISO_8859_1).stripLeading().toLowerCase(Locale.ROOT);
        return head.startsWith("<!doctype html") || head.startsWith("<html") || head.startsWith("<head")
                || head.startsWith("<body") || head.startsWith("<video");
    }

    private static boolean isHls(String contentType, URI uri, byte[] prefix) {
        if (contentType.contains("mpegurl")) {
            return true;
        }
        String path = uri.getPath() == null ? "" : uri.getPath().toLowerCase(Locale.ROOT);
        if (path.endsWith(".m3u8")) {
            return true;
        }
        String head = new String(prefix, StandardCharsets.ISO_8859_1).stripLeading().toLowerCase(Locale.ROOT);
        return head.startsWith("#extm3u");
    }

    private static String contentType(HttpResponse<?> response) {
        return response.headers().firstValue("content-type").orElse("").toLowerCase(Locale.ROOT);
    }

    private static long contentLength(HttpResponse<?> response) {
        String value = response.headers().firstValue("content-length").orElse("");
        try {
            return Long.parseLong(value.strip());
        } catch (NumberFormatException exception) {
            return -1;
        }
    }

    private static String readLimited(InputStream in, int limit) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buffer = new byte[8192];
        int total = 0;
        int read;
        while ((read = in.read(buffer)) != -1) {
            int remaining = limit - total;
            if (remaining <= 0) {
                break;
            }
            int length = Math.min(read, remaining);
            out.write(buffer, 0, length);
            total += length;
        }
        return out.toString(StandardCharsets.UTF_8);
    }

    private static void copyLimited(InputStream in, Path target) throws IOException {
        long total = 0;
        byte[] buffer = new byte[64 * 1024];
        try (var out = Files.newOutputStream(target)) {
            int read;
            while ((read = in.read(buffer)) != -1) {
                total += read;
                if (total > MAX_VIDEO_BYTES) {
                    throw new VideoImportException("视频超过 4GB 上限，无法导入");
                }
                out.write(buffer, 0, read);
            }
        }
    }

    private static String extractTitle(String html) {
        Matcher matcher = TITLE.matcher(html);
        if (!matcher.find()) {
            return null;
        }
        String title = decodeEntities(matcher.group(1).replaceAll("\\s+", " ").strip());
        return title.isBlank() ? null : title;
    }

    private static String decodeEntities(String value) {
        return value.replace("&amp;", "&").replace("&lt;", "<").replace("&gt;", ">")
                .replace("&quot;", "\"").replace("&#39;", "'").replace("&apos;", "'")
                .replace("&nbsp;", " ");
    }

    private String chooseTitle(String requested, String pageTitle, URI mediaUri, URI sourceUri) {
        String title = requested == null ? "" : requested.strip();
        if (title.isEmpty() && pageTitle != null) {
            title = pageTitle.strip();
        }
        if (title.isEmpty()) {
            title = fileName(mediaUri != null ? mediaUri : sourceUri);
        }
        if (title.isEmpty()) {
            title = "导入视频";
        }
        return truncate(title);
    }

    private static String fileName(URI uri) {
        String path = uri.getPath();
        if (path == null || path.isBlank()) {
            return "";
        }
        int slash = path.lastIndexOf('/');
        String name = slash < 0 ? path : path.substring(slash + 1);
        try {
            name = URLDecoder.decode(name, StandardCharsets.UTF_8);
        } catch (IllegalArgumentException exception) {
            return "";
        }
        return name.strip();
    }

    private static String truncate(String title) {
        if (title.codePointCount(0, title.length()) <= MAX_TITLE_CODE_POINTS) {
            return title;
        }
        return title.substring(0, title.offsetByCodePoints(0, MAX_TITLE_CODE_POINTS));
    }

    private static List<String> parseHosts(String hosts) {
        List<String> values = Arrays.stream((hosts == null ? "" : hosts).split(","))
                .map(String::strip)
                .map(value -> value.toLowerCase(Locale.ROOT))
                .filter(value -> !value.isEmpty())
                .toList();
        return values.isEmpty() ? List.of(DEFAULT_HOSTS) : values;
    }

    private static void closeQuietly(HttpResponse<InputStream> response) {
        try {
            response.body().close();
        } catch (IOException ignored) {
            // 连接由客户端回收。
        }
    }

    private static void deleteQuietly(Path directory) {
        if (directory == null) {
            return;
        }
        try {
            FileSystemUtils.deleteRecursively(directory);
        } catch (IOException exception) {
            LOGGER.warn("清理视频导入临时目录 {} 失败", directory, exception);
        }
    }

    private static void deleteQuietlyFile(Path file) {
        if (file == null) {
            return;
        }
        try {
            Files.deleteIfExists(file);
        } catch (IOException ignored) {
            // 临时文件会在系统清理时删除。
        }
    }

    private record Downloaded(Path file, String title, URI mediaUri) {
    }
}
