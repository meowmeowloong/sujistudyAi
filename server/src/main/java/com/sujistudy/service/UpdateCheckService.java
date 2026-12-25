package com.sujistudy.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Locale;
import java.util.regex.Pattern;

@Service
public class UpdateCheckService {

    private static final Logger log = LoggerFactory.getLogger(UpdateCheckService.class);
    private static final String DEFAULT_API_BASE_URL = "https://api.github.com";
    private static final Pattern REPO_PATTERN = Pattern.compile("^[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+$");
    private static final Duration CACHE_TTL = Duration.ofMinutes(30);
    private static final Duration FORCE_COOLDOWN = Duration.ofSeconds(15);
    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(3);
    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(5);
    private static final int MAX_NOTES_LENGTH = 600;

    private final String currentVersion;
    private final String releaseRepo;
    private final boolean enabled;
    private final String apiBaseUrl;
    private final ObjectMapper objectMapper;
    private final HttpClient httpClient;
    private final Clock clock;

    private volatile CachedResult cached;

    @Autowired
    public UpdateCheckService(
            @Value("${sujistudy.app.version:1.0.20}") String currentVersion,
            @Value("${sujistudy.app.release-repo:meowmeowloong/sujistudyAi}") String releaseRepo,
            @Value("${sujistudy.app.update-check-enabled:true}") boolean enabled,
            ObjectMapper objectMapper) {
        this(
                currentVersion,
                releaseRepo,
                enabled,
                DEFAULT_API_BASE_URL,
                objectMapper,
                HttpClient.newBuilder()
                        .connectTimeout(CONNECT_TIMEOUT)
                        .followRedirects(HttpClient.Redirect.NORMAL)
                        .build(),
                Clock.systemUTC()
        );
    }

    UpdateCheckService(
            String currentVersion,
            String releaseRepo,
            boolean enabled,
            String apiBaseUrl,
            ObjectMapper objectMapper,
            HttpClient httpClient,
            Clock clock) {
        this.currentVersion = cleanVersion(currentVersion);
        this.releaseRepo = releaseRepo == null ? "" : releaseRepo.strip();
        this.enabled = enabled;
        this.apiBaseUrl = trimTrailingSlash(apiBaseUrl == null || apiBaseUrl.isBlank()
                ? DEFAULT_API_BASE_URL
                : apiBaseUrl.strip());
        this.objectMapper = objectMapper;
        this.httpClient = httpClient;
        this.clock = clock;
    }

    public UpdateCheckResult check(boolean force) {
        if (!enabled) {
            return disabled(currentVersion, "已关闭自动更新检测");
        }
        if (!REPO_PATTERN.matcher(releaseRepo).matches()) {
            return disabled(currentVersion, "未配置有效的更新仓库地址");
        }

        Instant now = clock.instant();
        CachedResult existing = this.cached;
        if (isFresh(existing, now, force)) {
            return existing.result();
        }

        synchronized (this) {
            now = clock.instant();
            existing = this.cached;
            if (isFresh(existing, now, force)) {
                return existing.result();
            }

            UpdateCheckResult result = fetchLatest(now);
            this.cached = new CachedResult(result, now);
            return result;
        }
    }

    private boolean isFresh(CachedResult existing, Instant now, boolean force) {
        if (existing == null) {
            return false;
        }
        Duration age = Duration.between(existing.checkedAt(), now);
        if (age.isNegative()) {
            return false;
        }
        return age.compareTo(force ? FORCE_COOLDOWN : CACHE_TTL) < 0;
    }

    private UpdateCheckResult fetchLatest(Instant now) {
        String checkedAt = now.toString();
        String endpoint = apiBaseUrl + "/repos/" + releaseRepo + "/releases/latest";
        try {
            HttpRequest request = HttpRequest.newBuilder(URI.create(endpoint))
                    .timeout(REQUEST_TIMEOUT)
                    .header("Accept", "application/vnd.github+json")
                    .header("User-Agent", "SujiStudyAI/" + currentVersion)
                    .header("X-GitHub-Api-Version", "2022-11-28")
                    .GET()
                    .build();

            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
            int statusCode = response.statusCode();
            if (statusCode == 404) {
                return unavailable(currentVersion, checkedAt, "暂未找到已发布的版本");
            }
            if (statusCode == 403 || statusCode == 429) {
                return unavailable(currentVersion, checkedAt, "更新源请求过于频繁，请稍后再试");
            }
            if (statusCode < 200 || statusCode >= 300) {
                return unavailable(currentVersion, checkedAt, "暂时无法连接更新源（HTTP " + statusCode + "）");
            }

            JsonNode root = objectMapper.readTree(response.body());
            String tagName = textOrNull(root, "tag_name");
            String latestVersion = tagName == null ? null : cleanVersion(tagName);
            if (latestVersion == null || latestVersion.isBlank()) {
                return unavailable(currentVersion, checkedAt, "更新源返回的版本信息不完整");
            }

            String releaseUrl = safeHttpUrl(textOrNull(root, "html_url"));
            String publishedAt = textOrNull(root, "published_at");
            String releaseNotes = truncateNotes(textOrNull(root, "body"));
            AssetLinks assets = extractAssets(root.path("assets"));

            boolean hasUpdate = compareVersions(latestVersion, currentVersion) > 0;
            String status = hasUpdate ? "UPDATE_AVAILABLE" : "UP_TO_DATE";
            String message = hasUpdate
                    ? "发现新版本 v" + latestVersion
                    : "当前已是最新版本";

            return new UpdateCheckResult(
                    currentVersion,
                    latestVersion,
                    hasUpdate,
                    status,
                    releaseUrl,
                    assets.installerUrl(),
                    assets.portableUrl(),
                    publishedAt,
                    releaseNotes,
                    checkedAt,
                    message
            );
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return unavailable(currentVersion, checkedAt, "更新检测被中断");
        } catch (Exception ex) {
            log.debug("更新检测失败: {}", ex.getMessage());
            return unavailable(currentVersion, checkedAt, "暂时无法连接更新源，请检查网络后重试");
        }
    }

    private static AssetLinks extractAssets(JsonNode assetsNode) {
        if (!assetsNode.isArray()) {
            return new AssetLinks(null, null);
        }
        String fallbackExe = null;
        String setupExe = null;
        String portableZip = null;
        for (JsonNode asset : assetsNode) {
            String name = textOrNull(asset, "name");
            String url = safeHttpUrl(textOrNull(asset, "browser_download_url"));
            if (name == null || url == null) {
                continue;
            }
            String lower = name.toLowerCase(Locale.ROOT);
            if (lower.endsWith(".exe")) {
                if (lower.contains("setup") && setupExe == null) {
                    setupExe = url;
                } else if (fallbackExe == null) {
                    fallbackExe = url;
                }
            } else if (lower.endsWith(".zip") && portableZip == null) {
                portableZip = url;
            }
        }
        return new AssetLinks(setupExe != null ? setupExe : fallbackExe, portableZip);
    }

    static int compareVersions(String candidate, String baseline) {
        ParsedVersion left = parseVersion(candidate);
        ParsedVersion right = parseVersion(baseline);
        int maxLen = Math.max(left.parts().length, right.parts().length);
        for (int i = 0; i < maxLen; i++) {
            int l = i < left.parts().length ? left.parts()[i] : 0;
            int r = i < right.parts().length ? right.parts()[i] : 0;
            if (l != r) {
                return Integer.compare(l, r);
            }
        }
        boolean leftPre = left.prerelease() != null && !left.prerelease().isEmpty();
        boolean rightPre = right.prerelease() != null && !right.prerelease().isEmpty();
        if (leftPre == rightPre) {
            return leftPre ? left.prerelease().compareToIgnoreCase(right.prerelease()) : 0;
        }
        return leftPre ? -1 : 1;
    }

    private static ParsedVersion parseVersion(String raw) {
        String cleaned = cleanVersion(raw);
        int plusIndex = cleaned.indexOf('+');
        if (plusIndex >= 0) {
            cleaned = cleaned.substring(0, plusIndex);
        }
        int dashIndex = cleaned.indexOf('-');
        String core = dashIndex >= 0 ? cleaned.substring(0, dashIndex) : cleaned;
        String prerelease = dashIndex >= 0 ? cleaned.substring(dashIndex + 1) : "";
        String[] segments = core.split("\\.");
        int[] parts = new int[segments.length];
        for (int i = 0; i < segments.length; i++) {
            try {
                parts[i] = Integer.parseInt(segments[i].strip());
            } catch (NumberFormatException ignored) {
                parts[i] = 0;
            }
        }
        return new ParsedVersion(parts, prerelease);
    }

    private static String cleanVersion(String raw) {
        if (raw == null) {
            return "0.0.0";
        }
        String value = raw.strip();
        if (value.startsWith("v") || value.startsWith("V")) {
            value = value.substring(1).strip();
        }
        return value.isEmpty() ? "0.0.0" : value;
    }

    private static String safeHttpUrl(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            URI uri = URI.create(raw.strip());
            String scheme = uri.getScheme();
            if ("https".equalsIgnoreCase(scheme) || "http".equalsIgnoreCase(scheme)) {
                return uri.toString();
            }
            return null;
        } catch (IllegalArgumentException ignored) {
            return null;
        }
    }

    private static String textOrNull(JsonNode node, String field) {
        JsonNode value = node.path(field);
        if (value.isMissingNode() || value.isNull()) {
            return null;
        }
        String text = value.asText("").strip();
        return text.isEmpty() ? null : text;
    }

    private static String truncateNotes(String notes) {
        if (notes == null || notes.isBlank()) {
            return null;
        }
        String normalized = notes.replace("\r\n", "\n").strip();
        if (normalized.length() <= MAX_NOTES_LENGTH) {
            return normalized;
        }
        return normalized.substring(0, MAX_NOTES_LENGTH).strip() + "…";
    }

    private static String trimTrailingSlash(String value) {
        int end = value.length();
        while (end > 0 && value.charAt(end - 1) == '/') {
            end--;
        }
        return value.substring(0, end);
    }

    public static UpdateCheckResult disabled(String currentVersion, String message) {
        return new UpdateCheckResult(
                cleanVersion(currentVersion),
                null,
                false,
                "DISABLED",
                null,
                null,
                null,
                null,
                null,
                Instant.now().toString(),
                message
        );
    }

    private static UpdateCheckResult unavailable(String currentVersion, String checkedAt, String message) {
        return new UpdateCheckResult(
                cleanVersion(currentVersion),
                null,
                false,
                "UNAVAILABLE",
                null,
                null,
                null,
                null,
                null,
                checkedAt,
                message
        );
    }

    private record CachedResult(UpdateCheckResult result, Instant checkedAt) {
    }

    private record AssetLinks(String installerUrl, String portableUrl) {
    }

    private record ParsedVersion(int[] parts, String prerelease) {
    }

    public record UpdateCheckResult(
            String currentVersion,
            String latestVersion,
            boolean hasUpdate,
            String status,
            String releaseUrl,
            String installerUrl,
            String portableUrl,
            String publishedAt,
            String releaseNotes,
            String checkedAt,
            String message) {
    }
}
