package com.sujistudy.llm;

import com.sujistudy.auth.AuthConfigService;
import okhttp3.Dns;
import okhttp3.OkHttpClient;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.net.InetAddress;
import java.net.Proxy;
import java.net.URI;
import java.net.UnknownHostException;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.stream.Collectors;

@Component
public class ModelEndpointSecurity {

    private static final OkHttpClient SHARED_CLIENT = new OkHttpClient.Builder()
            .proxy(Proxy.NO_PROXY)
            .followRedirects(false)
            .followSslRedirects(false)
            .retryOnConnectionFailure(false)
            .connectTimeout(Duration.ofSeconds(10))
            .build();

    private final AuthConfigService authConfig;
    private final Set<String> allowlistedHosts;
    private final Dns resolver;

    public ModelEndpointSecurity(AuthConfigService authConfig) {
        this(authConfig, "", Dns.SYSTEM);
    }

    @Autowired
    public ModelEndpointSecurity(@Autowired(required = false) AuthConfigService authConfig,
                                 @Value("${SUJISTUDY_MODEL_URL_ALLOWLIST:}") String allowlist) {
        this(authConfig, allowlist, Dns.SYSTEM);
    }

    public ModelEndpointSecurity(AuthConfigService authConfig, String allowlist, Dns resolver) {
        this.authConfig = authConfig;
        this.allowlistedHosts = parseAllowlist(allowlist);
        this.resolver = resolver == null ? Dns.SYSTEM : resolver;
    }

    public boolean isCloudMode() {
        return authConfig != null && "cloud".equals(authConfig.config().deployMode());
    }

    public String validateBaseUrl(String baseUrl) {
        String validated = LlmConfigService.validateBaseUrl(baseUrl);
        validate(validated);
        return validated;
    }

    public void validate(String baseUrl) {
        validateAndResolve(baseUrl);
    }

    public List<InetAddress> validateAndResolve(String baseUrl) {
        String validated = LlmConfigService.validateBaseUrl(baseUrl);
        if (!isCloudMode()) {
            return List.of();
        }
        String host = stripBrackets(URI.create(validated).getHost());
        if (allowlistedHosts.contains(host.toLowerCase(Locale.ROOT))) {
            return lookup(host, resolver);
        }
        return resolvePublicAddresses(host, resolver);
    }

    public OkHttpClient httpClientFor(String baseUrl, Duration timeout, boolean enforceCloudPinning) {
        String validated = LlmConfigService.validateBaseUrl(baseUrl);
        List<InetAddress> addresses = enforceCloudPinning ? validateAndResolve(validated) : List.of();
        return pinnedClient(validated, timeout, addresses);
    }

    public static OkHttpClient unpinnedClient(Duration timeout) {
        return pinnedClient(null, timeout, List.of());
    }

    public static OkHttpClient pinnedClient(String baseUrl, Duration timeout, List<InetAddress> addresses) {
        OkHttpClient.Builder builder = SHARED_CLIENT.newBuilder()
                .callTimeout(timeout)
                .readTimeout(timeout)
                .writeTimeout(timeout);
        if (baseUrl != null && addresses != null && !addresses.isEmpty()) {
            String expectedHost = stripBrackets(URI.create(baseUrl).getHost());
            builder.dns(host -> {
                if (!stripBrackets(host).equalsIgnoreCase(expectedHost)) {
                    throw new UnknownHostException("目标主机与已校验地址不匹配");
                }
                return addresses;
            });
        }
        return builder.build();
    }

    public static List<InetAddress> resolvePublicAddresses(String host, Dns resolver) {
        List<InetAddress> addresses = lookup(host, resolver);
        if (addresses.stream().anyMatch(ModelEndpointSecurity::isReserved)) {
            throw new IllegalArgumentException("云端模式仅允许访问公网模型地址");
        }
        return addresses;
    }

    static boolean isReserved(InetAddress address) {
        if (address.isAnyLocalAddress() || address.isLoopbackAddress() || address.isLinkLocalAddress()
                || address.isSiteLocalAddress() || address.isMulticastAddress()) {
            return true;
        }
        byte[] bytes = address.getAddress();
        int first = Byte.toUnsignedInt(bytes[0]);
        int second = Byte.toUnsignedInt(bytes[1]);
        int third = Byte.toUnsignedInt(bytes[2]);
        if (bytes.length == 4) {
            return first == 0 || first >= 240
                    || first == 100 && (second & 0xc0) == 0x40
                    || first == 192 && (second == 0 && (third == 0 || third == 2) || second == 88 && third == 99)
                    || first == 198 && (second == 18 || second == 19 || second == 51 && third == 100)
                    || first == 203 && second == 0 && third == 113;
        }
        // 仅允许 IPv6 全球单播，排除特殊用途、文档与 6to4 前缀。
        return (first & 0xe0) != 0x20
                || first == 0x20 && (second == 0x02 || second == 0x01
                && (third <= 0x01 || third == 0x0d && Byte.toUnsignedInt(bytes[3]) == 0xb8))
                || first == 0x3f && second == 0xff && (third & 0xf0) == 0;
    }

    private static List<InetAddress> lookup(String host, Dns resolver) {
        String lookupHost = stripBrackets(host);
        List<InetAddress> addresses;
        try {
            addresses = resolver.lookup(lookupHost);
        } catch (UnknownHostException exception) {
            throw new IllegalArgumentException("模型地址的主机名无法解析");
        }
        if (addresses == null || addresses.isEmpty()) {
            throw new IllegalArgumentException("云端模式仅允许访问公网模型地址");
        }
        return List.copyOf(addresses);
    }

    private static String stripBrackets(String host) {
        if (host == null) {
            return "";
        }
        return host.startsWith("[") && host.endsWith("]") && host.length() > 2
                ? host.substring(1, host.length() - 1)
                : host;
    }

    private static Set<String> parseAllowlist(String allowlist) {
        if (allowlist == null || allowlist.isBlank()) {
            return Set.of();
        }
        return Arrays.stream(allowlist.split(","))
                .map(String::strip)
                .map(ModelEndpointSecurity::stripBrackets)
                .map(entry -> entry.toLowerCase(Locale.ROOT))
                .filter(entry -> !entry.isEmpty())
                .collect(Collectors.toUnmodifiableSet());
    }
}
