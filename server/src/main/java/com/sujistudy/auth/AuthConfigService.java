package com.sujistudy.auth;

import com.sujistudy.entity.SystemSettings;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

@Service
public class AuthConfigService {
    private static final Pattern EMAIL_LOCAL_PART = Pattern.compile(
            "[a-z0-9!#$%&'*+/=?^_`{|}~-]+(?:\\.[a-z0-9!#$%&'*+/=?^_`{|}~-]+)*");
    private static final String DOMAIN_LABEL = "[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?";
    private static final Pattern SMTP_DOMAIN = Pattern.compile(DOMAIN_LABEL + "(?:\\." + DOMAIN_LABEL + ")+");

    private final Config envDefaults;
    private volatile Config config;
    private long nextPublication;
    private long published;

    public AuthConfigService(String deployMode, String registration, String domains, String accountManagement) {
        this(deployMode, registration, domains, accountManagement, 20, true);
    }

    @Autowired
    public AuthConfigService(@Value("${SUJISTUDY_DEPLOY_MODE:local}") String deployMode,
                             @Value("${SUJISTUDY_REGISTRATION:jlu-email}") String registration,
                             @Value("${SUJISTUDY_ALLOWED_EMAIL_DOMAINS:jlu.edu.cn}") String domains,
                             @Value("${SUJISTUDY_ACCOUNT_MANAGEMENT:on}") String accountManagement,
                             @Value("${SUJISTUDY_DAILY_QUOTA:20}") int defaultDailyQuota) {
        this(deployMode, registration, domains, accountManagement, defaultDailyQuota, false);
    }

    private AuthConfigService(String deployMode, String registration, String domains,
                              String accountManagement, int defaultDailyQuota, boolean initializedByDefault) {
        if (defaultDailyQuota < 0) {
            throw new IllegalArgumentException("SUJISTUDY_DAILY_QUOTA 不能小于 0");
        }
        String mode = switch (normalize(deployMode)) {
            case "local" -> "local";
            case "cloud" -> "cloud";
            case "desktop" -> "desktop";
            default -> throw new IllegalArgumentException("SUJISTUDY_DEPLOY_MODE 必须为 local、cloud 或 desktop");
        };
        String registrationMode = switch (normalize(registration)) {
            case "off" -> "off";
            case "open" -> "open";
            case "jlu-email" -> "jlu-email";
            default -> throw new IllegalArgumentException("SUJISTUDY_REGISTRATION 必须为 off、open 或 jlu-email");
        };
        boolean managementEnabled = switch (normalize(accountManagement)) {
            case "on" -> true;
            case "off" -> false;
            default -> throw new IllegalArgumentException("SUJISTUDY_ACCOUNT_MANAGEMENT 必须为 on 或 off");
        };
        List<String> allowedDomains = parseDomains(domains);
        this.envDefaults = new Config(mode, registrationMode, allowedDomains, managementEnabled,
                initializedByDefault, defaultDailyQuota);
        this.config = this.envDefaults;
    }

    public Config config() {
        return config;
    }

    public Config envDefaults() {
        return envDefaults;
    }

    public void apply(SystemSettings settings) {
        applyAfterCommit(settings);
    }

    synchronized Config applyAfterCommit(SystemSettings settings) {
        Config next = configFrom(settings);
        long publication = ++nextPublication;
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    publish(next, publication);
                }
            });
        } else {
            publish(next, publication);
        }
        return next;
    }

    private synchronized void publish(Config next, long publication) {
        if (publication > published) {
            config = next;
            published = publication;
        }
    }

    Config configFrom(SystemSettings settings) {
        String mode = normalizeDeployMode(settings.getDeployMode());
        String regMode = normalizeRegistrationMode(settings.getRegistrationMode());
        List<String> domains = parseDomains(settings.getAllowedEmailDomains());
        int dailyQuota = Math.max(0, settings.getDefaultDailyQuota());
        return new Config(mode, regMode, domains, envDefaults.accountManagementEnabled(), settings.isInitialized(),
                dailyQuota, settings.isEmailVerifyEnabled());
    }

    public boolean registrationEnabled() {
        Config current = config;
        return current.accountManagementEnabled() && !"off".equals(current.registrationMode());
    }

    public boolean requiresEmailLogin() {
        Config current = config;
        return "cloud".equals(current.deployMode()) && !"open".equals(current.registrationMode());
    }

    public boolean allowsEmail(String email) {
        List<String> domains = config.allowedEmailDomains();
        return isValidEmailSyntax(email) && (domains.isEmpty() || domains.contains(emailDomain(email)));
    }

    public static boolean isValidEmailSyntax(String email) {
        String address = normalize(email);
        int separator = address.lastIndexOf('@');
        if (address.length() > 255 || separator <= 0 || separator > 64) {
            return false;
        }
        String domain = address.substring(separator + 1);
        return !domain.isEmpty() && domain.contains(".")
                && !domain.startsWith(".") && !domain.endsWith(".")
                && EMAIL_LOCAL_PART.matcher(address.substring(0, separator)).matches();
    }

    static boolean isValidSmtpEmailSyntax(String email) {
        return isValidEmailSyntax(email) && email.strip().length() <= 254
                && SMTP_DOMAIN.matcher(emailDomain(email)).matches();
    }

    public static String emailDomain(String email) {
        String address = normalize(email);
        int separator = address.lastIndexOf('@');
        return separator > 0 ? address.substring(separator + 1) : "";
    }

    public static String normalizeDeployMode(String value) {
        return switch (normalize(value)) {
            case "local" -> "local";
            case "cloud" -> "cloud";
            case "desktop" -> "desktop";
            default -> throw new IllegalArgumentException("部署形态必须为 local、cloud 或 desktop");
        };
    }

    public static String normalizeRegistrationMode(String value) {
        return switch (normalize(value)) {
            case "off" -> "off";
            case "open" -> "open";
            case "jlu-email" -> "jlu-email";
            default -> throw new IllegalArgumentException("注册模式必须为 off、open 或 jlu-email");
        };
    }

    public static List<String> parseDomains(String domains) {
        if (domains == null || domains.isBlank()) {
            return List.of();
        }
        return Arrays.stream(domains.split(","))
                .map(AuthConfigService::normalize)
                .filter(domain -> !domain.isEmpty())
                .distinct()
                .toList();
    }

    public static String formatDomains(List<String> domains) {
        if (domains == null || domains.isEmpty()) {
            return "";
        }
        return domains.stream()
                .map(AuthConfigService::normalize)
                .filter(domain -> !domain.isEmpty())
                .distinct()
                .collect(java.util.stream.Collectors.joining(","));
    }

    public static String normalize(String value) {
        return value == null ? "" : value.strip().toLowerCase(Locale.ROOT);
    }

    public record Config(String deployMode, String registrationMode, List<String> allowedEmailDomains,
                         boolean accountManagementEnabled, boolean initialized, int defaultDailyQuota,
                         boolean emailVerifyEnabled) {
        public Config(String deployMode, String registrationMode, List<String> allowedEmailDomains,
                      boolean accountManagementEnabled) {
            this(deployMode, registrationMode, allowedEmailDomains, accountManagementEnabled, true, 20);
        }

        public Config(String deployMode, String registrationMode, List<String> allowedEmailDomains,
                      boolean accountManagementEnabled, boolean initialized, int defaultDailyQuota) {
            this(deployMode, registrationMode, allowedEmailDomains, accountManagementEnabled, initialized,
                    defaultDailyQuota, false);
        }
    }
}
