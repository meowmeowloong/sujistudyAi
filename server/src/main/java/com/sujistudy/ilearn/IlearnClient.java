package com.sujistudy.ilearn;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sujistudy.videoimport.VideoImportException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.CookieManager;
import java.net.HttpCookie;
import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.net.UnknownHostException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.LongConsumer;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@Component
public class IlearnClient {

    private static final Logger LOGGER = LoggerFactory.getLogger(IlearnClient.class);

    static final String CAS_BASE = "https://cas.jlu.edu.cn/tpass";
    static final String CAS_SERVICE = "https://jwcidentity.jlu.edu.cn/iplat-pass-jlu/thirdLogin/jlu/login";
    static final String ILEARN_CAS = "https://ilearn.jlu.edu.cn/cas-server";
    static final String ILEARN_IPLAT = "https://ilearn.jlu.edu.cn/iplat";
    static final String ILEARNTEC = "https://ilearntec.jlu.edu.cn";
    static final String ILEARNRES = "https://ilearnres.jlu.edu.cn";

    static final long MAX_VIDEO_BYTES = 4L * 1024 * 1024 * 1024;
    static final Duration DEFAULT_REQUEST_TIMEOUT = Duration.ofSeconds(60);
    static final Duration VIDEO_DOWNLOAD_TIMEOUT = Duration.ofMinutes(30);
    private static final int MAX_SUBTITLE_BYTES = 20 * 1024 * 1024;
    private static final int MAX_REDIRECTS = 10;
    private static final int MAX_DOWNLOAD_REDIRECTS = 10;
    private static final int MAX_CAS_SSO_HOPS = 3;
    private static final String USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36";

    private static final Pattern INPUT_TAG = Pattern.compile("(?is)<input\\b[^>]*>");
    private static final Pattern HTML_ATTR = Pattern.compile(
            "(?is)\\b([a-zA-Z0-9_:-]+)\\s*=\\s*(?:\"([^\"]*)\"|'([^']*)'|([^\\s\"'=<>`]+))");
    private static final Pattern RECHECK_INDICATOR = Pattern.compile(
            "(?is)(?:name\\s*=\\s*[\"']?WxCode[\"']?|id\\s*=\\s*[\"']?WxCode[\"']?|/recheckcode\\b|\\brecheck_mobile\\b|\\brecheck\\b)");
    private static final List<String> WRONG_PASSWORD_KEYWORDS = List.of(
            "用户名或密码错误",
            "账号或密码错误",
            "用户名或密码有误",
            "账号或密码有误",
            "密码错误",
            "密码有误"
    );
    private static final List<String> SESSION_EXPIRED_KEYWORDS = List.of(
            "登录", "失效", "过期", "未认证", "无权访问", "timeout", "unauthorized", "not login", "session"
    );
    private static final long[] DEFAULT_STUDYCENTER_RETRY_DELAYS_MS = {150L, 300L, 500L};

    private final HttpClient httpClient;
    private final HostAddressResolver resolver;
    private final ObjectMapper objectMapper;
    private final Clock clock;
    private final long[] retryDelaysMs;

    @Autowired
    public IlearnClient(ObjectMapper objectMapper) {
        this(HttpClient.newBuilder()
                        .followRedirects(HttpClient.Redirect.NEVER)
                        .connectTimeout(Duration.ofSeconds(15))
                        .build(),
                InetAddress::getAllByName,
                objectMapper,
                Clock.systemUTC(),
                DEFAULT_STUDYCENTER_RETRY_DELAYS_MS);
    }

    IlearnClient(HttpClient httpClient, HostAddressResolver resolver, ObjectMapper objectMapper, Clock clock) {
        this(httpClient, resolver, objectMapper, clock, new long[]{0L, 0L, 0L});
    }

    IlearnClient(HttpClient httpClient, HostAddressResolver resolver, ObjectMapper objectMapper, Clock clock,
                 long[] retryDelaysMs) {
        this.httpClient = httpClient;
        this.resolver = resolver;
        this.objectMapper = objectMapper;
        this.clock = clock;
        this.retryDelaysMs = retryDelaysMs;
    }

    public CasLoginStep submitCasLogin(CookieManager cookieManager, String username, String password) {
        String loginUrl = casLoginUrl();
        HttpResponse<String> pageResponse = getStringFollowingRedirects(cookieManager, URI.create(loginUrl), Map.of(), false);
        String loginHtml = pageResponse.body();
        String lt = extractInputByNameOrId(loginHtml, "lt");
        String execution = extractInputByNameOrId(loginHtml, "execution");
        if (isBlank(lt) || isBlank(execution)) {
            return new CasLoginStep(CasLoginStep.Outcome.FAILED, "未能获取统一身份认证登录参数，请稍后重试",
                    null, null, null, null, null);
        }

        String rsa = JluCasDesCipher.encrypt(username + password + lt, "1", "2", "3");
        Map<String, String> form = new LinkedHashMap<>();
        form.put("rsa", rsa);
        form.put("ul", String.valueOf(username.length()));
        form.put("pl", String.valueOf(password.length()));
        form.put("sl", "0");
        form.put("lt", lt);
        form.put("execution", execution);
        form.put("_eventId", "submit");

        HttpResponse<String> submitResponse = postFormFollowingRedirects(
                cookieManager, URI.create(loginUrl), form, Map.of("Referer", loginUrl));
        String html = submitResponse.body() == null ? "" : submitResponse.body();

        if (containsWrongPassword(html)) {
            return new CasLoginStep(CasLoginStep.Outcome.WRONG_PASSWORD, "账号或密码错误，请重新输入",
                    null, null, null, null, null);
        }

        String casUsername = extractInputById(html, "username");
        String casPassword = extractInputById(html, "password");
        if (!isBlank(casUsername) && !isBlank(casPassword)) {
            return new CasLoginStep(CasLoginStep.Outcome.TRANSIT_READY, null,
                    casUsername, casPassword, null, null, null);
        }

        if (isWechatChallenge(html)) {
            String nextLt = firstNonBlank(extractInputByNameOrId(html, "lt"), lt);
            String nextExecution = firstNonBlank(extractInputByNameOrId(html, "execution"), "e1s2");
            String nextEventId = firstNonBlank(extractInputByNameOrId(html, "_eventId"), "submit");
            return new CasLoginStep(CasLoginStep.Outcome.NEED_WECHAT_CODE,
                    "当前设备需要微信二次认证，请输入图形验证码并获取微信验证码",
                    null, null, nextLt, nextExecution, nextEventId);
        }

        return new CasLoginStep(CasLoginStep.Outcome.FAILED, "统一身份认证登录失败，请稍后重试",
                null, null, null, null, null);
    }

    public CaptchaImage fetchCaptcha(CookieManager cookieManager) {
        URI uri = URI.create(CAS_BASE + "/code?" + clock.millis());
        HttpResponse<byte[]> response = send(cookieManager, uri, "GET", null, null,
                Map.of("Referer", casLoginUrl()), true, true, HttpResponse.BodyHandlers.ofByteArray());
        if (response.statusCode() != 200 || response.body() == null || response.body().length == 0) {
            throw new VideoImportException("获取图形验证码失败（HTTP " + response.statusCode() + "）");
        }
        String contentType = response.headers().firstValue("content-type").orElse("image/jpeg");
        return new CaptchaImage(response.body(), contentType);
    }

    public WechatCodeResult requestWechatCode(CookieManager cookieManager, String imageCaptcha) {
        removeCookieByName(cookieManager, "recheck_mobile_error_info");
        HttpCookie countdown = new HttpCookie("recheck_djsendtime", String.valueOf(clock.millis() + 120_000L));
        countdown.setDomain("cas.jlu.edu.cn");
        countdown.setPath("/tpass/");
        countdown.setVersion(0);
        countdown.setMaxAge(-1);
        cookieManager.getCookieStore().add(URI.create(CAS_BASE + "/"), countdown);

        URI uri = URI.create(CAS_BASE + "/recheckcode?code=" + urlEncode(imageCaptcha.strip())
                + "&t=" + clock.millis());
        Map<String, String> headers = Map.of(
                "X-Requested-With", "XMLHttpRequest",
                "Referer", casLoginUrl());
        HttpResponse<String> response = send(cookieManager, uri, "GET", null, null, headers,
                true, true, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));

        String errorInfo = extractCookieValue(response, cookieManager, "recheck_mobile_error_info");
        String normalized = errorInfo == null ? "" : decodeUrlQuietly(errorInfo).strip().toLowerCase(Locale.ROOT);
        return switch (normalized) {
            case "success" -> new WechatCodeResult("SUCCESS", "微信验证码已发送，请在微信／企业微信中查收");
            case "img_code_error" -> new WechatCodeResult("CAPTCHA_ERROR", "图形验证码错误，请刷新后重试");
            case "get_times_more" -> new WechatCodeResult("TOO_FREQUENT", "获取微信验证码过于频繁，请稍后再试");
            case "get_session_error" -> new WechatCodeResult("SESSION_EXPIRED", "二次认证会话已过期，请重新登录");
            default -> new WechatCodeResult("FAILED", "发送微信验证码失败，请检查图形验证码或重试");
        };
    }

    public CasLoginStep submitWechatVerification(CookieManager cookieManager, String lt, String execution,
                                                 String eventId, String imageCaptcha, String wechatCode) {
        String loginUrl = casLoginUrl();
        Map<String, String> form = new LinkedHashMap<>();
        form.put("rsa", "");
        form.put("ul", "");
        form.put("pl", "");
        form.put("sl", "");
        form.put("lt", lt == null ? "" : lt);
        form.put("execution", isBlank(execution) ? "e1s2" : execution);
        form.put("_eventId", isBlank(eventId) ? "submit" : eventId);
        form.put("code", imageCaptcha.strip());
        form.put("WxCode", wechatCode.strip());
        form.put("not_exit_number", "");
        form.put("service_id", "");

        String encodedForm = encodeForm(form);
        HttpResponse<String> response = send(cookieManager, URI.create(loginUrl), "POST", encodedForm,
                "application/x-www-form-urlencoded", Map.of("Referer", loginUrl),
                true, true, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));

        int status = response.statusCode();
        if (isRedirect(status)) {
            String location = response.headers().firstValue("location").orElse(null);
            if (isBlank(location)) {
                return new CasLoginStep(CasLoginStep.Outcome.FAILED, "二次认证重定向缺少目标地址",
                        null, null, lt, execution, eventId);
            }
            URI nextUri = URI.create(loginUrl).resolve(location.strip());
            HttpResponse<String> transitResponse = getStringFollowingRedirects(cookieManager, nextUri, Map.of(), false);
            String html = transitResponse.body() == null ? "" : transitResponse.body();
            String casUsername = extractInputById(html, "username");
            String casPassword = extractInputById(html, "password");
            if (!isBlank(casUsername) && !isBlank(casPassword)) {
                return new CasLoginStep(CasLoginStep.Outcome.TRANSIT_READY, null,
                        casUsername, casPassword, null, null, null);
            }
            return new CasLoginStep(CasLoginStep.Outcome.FAILED, "二次认证已跳转但未获取到学在吉大中转凭据",
                    null, null, lt, execution, eventId);
        }

        String html = response.body() == null ? "" : response.body();
        String casUsername = extractInputById(html, "username");
        String casPassword = extractInputById(html, "password");
        if (!isBlank(casUsername) && !isBlank(casPassword)) {
            return new CasLoginStep(CasLoginStep.Outcome.TRANSIT_READY, null,
                    casUsername, casPassword, null, null, null);
        }

        String nextLt = firstNonBlank(extractInputByNameOrId(html, "lt"), lt);
        String nextExecution = firstNonBlank(extractInputByNameOrId(html, "execution"), execution);
        String nextEventId = firstNonBlank(extractInputByNameOrId(html, "_eventId"), eventId);
        if (html.contains("会话") && (html.contains("过期") || html.contains("失效") || html.contains("超时"))) {
            return new CasLoginStep(CasLoginStep.Outcome.SESSION_EXPIRED, "二次认证会话已过期，请重新登录",
                    null, null, null, null, null);
        }
        return new CasLoginStep(CasLoginStep.Outcome.WRONG_CODE, "图形验证码或微信验证码错误，请重试",
                null, null, nextLt, nextExecution, nextEventId);
    }

    public String initQrLogin(CookieManager cookieManager, String uuid) {
        URI loginUri = URI.create(casLoginUrl());
        HttpResponse<String> response = getStringFollowingRedirects(cookieManager, loginUri, Map.of(), false);
        int status = response.statusCode();
        if (status < 200 || status >= 300) {
            LOGGER.warn("初始化吉大扫码登录失败 path={} status={} cookies={}",
                    safeUrlPath(loginUri), status, summarizeCookies(cookieManager));
            throw new VideoImportException("初始化吉大扫码登录失败，请稍后重试");
        }
        String encodedService = urlEncode(CAS_SERVICE);
        String truncated = encodedService.length() > 100 ? encodedService.substring(0, 100) : encodedService;
        return CAS_BASE + "/qyQrLogin?uuid=" + urlEncode(uuid) + "&service=" + truncated;
    }

    public CasLoginStep pollQrLoginStatus(CookieManager cookieManager, String uuid) {
        URI checkUri = URI.create(CAS_BASE + "/checkQRCodeScan?random=" + Math.random() + "&uuid=" + urlEncode(uuid));
        Map<String, String> headers = Map.of(
                "Referer", casLoginUrl(),
                "X-Requested-With", "XMLHttpRequest");
        HttpResponse<String> response = send(cookieManager, checkUri, "GET", null, null, headers,
                true, true, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        int status = response.statusCode();
        if (status < 200 || status >= 300) {
            LOGGER.warn("轮询吉大扫码状态失败 path={} status={} cookies={}",
                    safeUrlPath(checkUri), status, summarizeCookies(cookieManager));
            return new CasLoginStep(CasLoginStep.Outcome.FAILED,
                    "轮询吉大扫码状态失败（HTTP " + status + "）",
                    null, null, null, null, null);
        }

        String body = response.body();
        if (isBlank(body)) {
            return new CasLoginStep(CasLoginStep.Outcome.QR_PENDING, "等待使用智慧吉大扫码",
                    null, null, null, null, null);
        }
        JsonNode json;
        try {
            json = objectMapper.readTree(body);
        } catch (JsonProcessingException exception) {
            return new CasLoginStep(CasLoginStep.Outcome.QR_PENDING, "等待使用智慧吉大扫码",
                    null, null, null, null, null);
        }
        if (json == null || !json.isObject()) {
            return new CasLoginStep(CasLoginStep.Outcome.QR_PENDING, "等待使用智慧吉大扫码",
                    null, null, null, null, null);
        }

        LOGGER.info("学在吉大扫码已确认，开始换取中转凭据 cookies={}", summarizeCookies(cookieManager));
        URI loginUri = URI.create(casLoginUrl());
        HttpResponse<String> casResponse = getStringFollowingRedirects(cookieManager, loginUri, Map.of(), false, true);
        HttpResponse<String> lastResponse = casResponse;
        String html = casResponse.body() == null ? "" : casResponse.body();
        String casUsername = extractInputById(html, "username");
        String casPassword = extractInputById(html, "password");

        if (isBlank(casUsername) || isBlank(casPassword)) {
            String redirectUrl = firstNonBlank(textOrNull(json, "redirect_url"), textOrNull(json, "redirectUrl"));
            if (!isBlank(redirectUrl)) {
                URI redirectUri = parseAndValidateJluRedirect(loginUri, redirectUrl, cookieManager);
                if (redirectUri == null) {
                    return new CasLoginStep(CasLoginStep.Outcome.FAILED, "扫码回调地址域名受限，已拒绝跳转",
                            null, null, null, null, null);
                }
                HttpResponse<String> redirectResponse = getStringFollowingJluRedirects(cookieManager, redirectUri);
                if (redirectResponse == null) {
                    return new CasLoginStep(CasLoginStep.Outcome.FAILED, "扫码回调地址域名受限，已拒绝跳转",
                            null, null, null, null, null);
                }
                lastResponse = redirectResponse;
                String redirectHtml = redirectResponse.body() == null ? "" : redirectResponse.body();
                casUsername = extractInputById(redirectHtml, "username");
                casPassword = extractInputById(redirectHtml, "password");
            }
        }

        if (!isBlank(casUsername) && !isBlank(casPassword)) {
            return new CasLoginStep(CasLoginStep.Outcome.TRANSIT_READY, null,
                    casUsername, casPassword, null, null, null);
        }

        LOGGER.warn("学在吉大扫码已确认但未获取到中转凭据 status={} final={} cookies={}",
                lastResponse.statusCode(), safeUrlPath(lastResponse.uri()), summarizeCookies(cookieManager));
        return new CasLoginStep(CasLoginStep.Outcome.FAILED,
                "扫码已确认但未获取到学在吉大中转凭据，请刷新重试或改用密码登录",
                null, null, null, null, null);
    }

    public IlearnSessionStore.StudentInfo completeIlearnSso(CookieManager cookieManager, String casUsername,
                                                            String casPassword) {
        long ts1 = clock.millis();
        URI getLtUri = URI.create(ILEARN_CAS + "/login?service=" + urlEncode(ILEARNTEC + "/")
                + "&get-lt=true&callback=jsonpcallback&n=" + (ts1 + 1) + "&_=" + ts1);
        HttpResponse<String> ltResponse = getStringFollowingRedirects(cookieManager, getLtUri, Map.of(), false, true);
        LOGGER.info("学在吉大 SSO[1/6 get-lt] path={} status={} final={} cookies={}",
                safeUrlPath(getLtUri), ltResponse.statusCode(), safeUrlPath(ltResponse.uri()), summarizeCookies(cookieManager));
        JsonNode ltJson = parseJsonp(ltResponse.body());
        String lt = textOrNull(ltJson, "lt");
        String execution = textOrNull(ltJson, "execution");
        if (isBlank(lt) || isBlank(execution)) {
            throw new VideoImportException("学在吉大单点登录初始化失败，请重试");
        }

        long ts2 = clock.millis();
        String passwordBase64 = Base64.getEncoder().encodeToString(casPassword.getBytes(StandardCharsets.UTF_8));
        URI loginUri = URI.create(ILEARN_CAS + "/login?service=" + urlEncode(ILEARNTEC + "/")
                + "&username=" + urlEncode(casUsername)
                + "&password=" + urlEncode(passwordBase64)
                + "&isajax=true&isframe=true&_eventId=submit"
                + "&lt=" + urlEncode(lt)
                + "&execution=" + urlEncode(execution)
                + "&type=pwd&callback=logincallback&n=" + (ts2 + 1) + "&_=" + ts2);
        HttpResponse<String> ticketResponse = getStringFollowingRedirects(cookieManager, loginUri, Map.of(), false, true);
        LOGGER.info("学在吉大 SSO[2/6 login] path={} status={} final={} cookies={}",
                safeUrlPath(loginUri), ticketResponse.statusCode(), safeUrlPath(ticketResponse.uri()), summarizeCookies(cookieManager));
        JsonNode ticketJson = parseJsonp(ticketResponse.body());
        String loginFlag = textOrNull(ticketJson, "login");
        String ticket = textOrNull(ticketJson, "ticket");
        if ("fails".equalsIgnoreCase(loginFlag) || isBlank(ticket)) {
            throw new VideoImportException("学在吉大单点登录换票失败，请重试");
        }

        URI ssoServiceUri = URI.create(ILEARN_IPLAT + "/ssoservice?ssoservice=" + urlEncode(ILEARNTEC + "/")
                + "&ticket=" + urlEncode(ticket));
        HttpResponse<String> ssoResponse = getStringFollowingRedirects(cookieManager, ssoServiceUri, Map.of(), false, true);
        LOGGER.info("学在吉大 SSO[3/6 ssoservice] path={} status={} final={} cookies={}",
                safeUrlPath(ssoServiceUri), ssoResponse.statusCode(), safeUrlPath(ssoResponse.uri()), summarizeCookies(cookieManager));

        URI courseMainUri = URI.create(ILEARNTEC + "/coursecenter/main/index");
        HttpResponse<String> courseMainResponse = getStringFollowingRedirects(cookieManager, courseMainUri, Map.of(), false, true);
        LOGGER.info("学在吉大 SSO[4/6 coursecenter] path={} status={} final={} cookies={}",
                safeUrlPath(courseMainUri), courseMainResponse.statusCode(), safeUrlPath(courseMainResponse.uri()), summarizeCookies(cookieManager));

        boolean studyCenterFallbackDone = establishStudyCenterSession(cookieManager);
        JsonNode data = fetchUserInfo(cookieManager, studyCenterFallbackDone);
        String studentName = firstNonBlank(
                textOrNull(data, "studentName"),
                textOrNull(data, "realName"),
                textOrNull(data, "userName"));
        String studentNo = firstNonBlank(
                textOrNull(data, "studyNo"),
                textOrNull(data, "studentNo"),
                textOrNull(data, "userName"));
        String schoolName = firstNonBlank(
                textOrNull(data, "schoolName"),
                textOrNull(data, "collegeName"));
        return new IlearnSessionStore.StudentInfo(studentName, studentNo, schoolName);
    }

    private boolean establishStudyCenterSession(CookieManager cookieManager) {
        URI studyCenterCasUri = URI.create(ILEARN_CAS + "/login?service="
                + urlEncode(ILEARNTEC + "/studycenter/platform/main/index"));
        URI studyCenterDirectUri = URI.create(ILEARNTEC + "/studycenter/platform/main/index");
        boolean fallbackDone = false;
        int lastStatus = 0;

        for (int attempt = 1; attempt <= 4; attempt++) {
            if (attempt > 1) {
                sleepRetryDelay(attempt - 2);
            }
            URI targetUri;
            if (attempt == 3 && lastStatus >= 500) {
                removeHostCookieByName(cookieManager, "ilearntec.jlu.edu.cn", "SESSION");
                fallbackDone = true;
                targetUri = studyCenterDirectUri;
            } else {
                targetUri = studyCenterCasUri;
            }

            HttpResponse<String> response = getStringFollowingRedirects(cookieManager, targetUri, Map.of(), false, true);
            lastStatus = response.statusCode();
            LOGGER.info("学在吉大 SSO[5/6 studycenter attempt={}/4] path={} status={} final={} cookies={}",
                    attempt, safeUrlPath(targetUri), lastStatus, safeUrlPath(response.uri()), summarizeCookies(cookieManager));
            if (lastStatus >= 200 && lastStatus < 300) {
                return fallbackDone;
            }
            LOGGER.warn("学在吉大 SSO[5/6 studycenter attempt={}/4] 非 2xx 响应 status={} final={} body={}",
                    attempt, lastStatus, safeUrlPath(response.uri()), summarizeBodySnippet(response.body()));
        }
        return fallbackDone;
    }

    private JsonNode fetchUserInfo(CookieManager cookieManager, boolean studyCenterFallbackDone) {
        URI userInfoUri = URI.create(ILEARNTEC + "/studycenter/platform/public/getUserInfo");
        HttpResponse<String> userInfoResponse = send(cookieManager, userInfoUri, "POST", "",
                "text/plain; charset=UTF-8", Map.of("Referer", ILEARNTEC + "/studycenter/platform/main/index"),
                true, true, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        LOGGER.info("学在吉大 SSO[6/6 getUserInfo] path={} status={} final={} cookies={}",
                safeUrlPath(userInfoUri), userInfoResponse.statusCode(), safeUrlPath(userInfoResponse.uri()), summarizeCookies(cookieManager));
        try {
            return parseApiData(userInfoResponse, cookieManager);
        } catch (IlearnSessionExpiredException exception) {
            if (studyCenterFallbackDone) {
                throw exception;
            }
            LOGGER.warn("学在吉大 SSO[6/6 getUserInfo] 返回未登录或 5101，清除 ilearntec SESSION 并执行一次 studycenter 兜底重试");
            removeHostCookieByName(cookieManager, "ilearntec.jlu.edu.cn", "SESSION");
            URI studyCenterDirectUri = URI.create(ILEARNTEC + "/studycenter/platform/main/index");
            HttpResponse<String> fallbackResp = getStringFollowingRedirects(cookieManager, studyCenterDirectUri, Map.of(), false, true);
            LOGGER.info("学在吉大 SSO[6/6 studycenter-fallback] path={} status={} final={} cookies={}",
                    safeUrlPath(studyCenterDirectUri), fallbackResp.statusCode(), safeUrlPath(fallbackResp.uri()), summarizeCookies(cookieManager));
            HttpResponse<String> retryResponse = send(cookieManager, userInfoUri, "POST", "",
                    "text/plain; charset=UTF-8", Map.of("Referer", ILEARNTEC + "/studycenter/platform/main/index"),
                    true, true, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            LOGGER.info("学在吉大 SSO[6/6 getUserInfo-retry] path={} status={} final={} cookies={}",
                    safeUrlPath(userInfoUri), retryResponse.statusCode(), safeUrlPath(retryResponse.uri()), summarizeCookies(cookieManager));
            return parseApiData(retryResponse, cookieManager);
        }
    }

    private void sleepRetryDelay(int index) {
        if (retryDelaysMs == null || index < 0 || index >= retryDelaysMs.length) {
            return;
        }
        long delayMs = retryDelaysMs[index];
        if (delayMs <= 0) {
            return;
        }
        try {
            Thread.sleep(delayMs);
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new VideoImportException("学在吉大请求被中断，请重试", exception);
        }
    }

    public List<IlearnTerm> listTerms(CookieManager cookieManager) {
        URI uri = URI.create(ILEARNTEC + "/studycenter/platform/common/termList");
        JsonNode data = callIlearntecApiWithRecovery(cookieManager, "termList", false,
                () -> postJsonCheckingSession(cookieManager, uri));
        JsonNode list = data.has("dataList") && data.get("dataList").isArray()
                ? data.get("dataList") : (data.isArray() ? data : null);
        if (list == null) {
            return List.of();
        }
        List<IlearnTerm> terms = new ArrayList<>();
        for (JsonNode item : list) {
            String id = firstNonBlank(textOrNull(item, "id"), textOrNull(item, "termId"));
            String year = firstNonBlank(textOrNull(item, "year"), textOrNull(item, "termYear"));
            String num = firstNonBlank(textOrNull(item, "num"), textOrNull(item, "termNum"), textOrNull(item, "term"));
            String name = firstNonBlank(textOrNull(item, "name"), textOrNull(item, "termName"));
            String label = firstNonBlank(textOrNull(item, "label"), name,
                    (!isBlank(year) && !isBlank(num)) ? year + " 第" + num + "学期" : id);
            boolean selected = parseBoolean(item, "selected") || parseBoolean(item, "current")
                    || parseBoolean(item, "isCurrent");
            terms.add(new IlearnTerm(
                    nullToEmpty(id),
                    nullToEmpty(year),
                    nullToEmpty(num),
                    nullToEmpty(name),
                    nullToEmpty(label),
                    selected));
        }
        return terms;
    }

    public List<IlearnCourse> listCourses(CookieManager cookieManager, String year, String term) {
        URI uri = URI.create(ILEARNTEC + "/studycenter/platform/classroom/myClassroom?termYear="
                + urlEncode(year) + "&term=" + urlEncode(term));
        JsonNode data = callIlearntecApiWithRecovery(cookieManager, "myClassroom", false,
                () -> getStringFollowingRedirects(cookieManager, uri,
                        Map.of("Referer", ILEARNTEC + "/studycenter/platform/main/index"), true));
        JsonNode list = data.has("dataList") && data.get("dataList").isArray()
                ? data.get("dataList") : (data.isArray() ? data : null);
        if (list == null) {
            return List.of();
        }
        List<IlearnCourse> courses = new ArrayList<>();
        for (JsonNode item : list) {
            String classId = firstNonBlank(textOrNull(item, "classId"), textOrNull(item, "teachClassId"),
                    textOrNull(item, "id"));
            String id = firstNonBlank(textOrNull(item, "id"), classId);
            String courseId = textOrNull(item, "courseId");
            String courseName = firstNonBlank(textOrNull(item, "courseName"), textOrNull(item, "name"));
            String teacherName = firstNonBlank(textOrNull(item, "teacherName"), textOrNull(item, "mainTeacherName"),
                    textOrNull(item, "teacherNames"));
            String termId = textOrNull(item, "termId");
            String weekTime = firstNonBlank(textOrNull(item, "weekTime"), textOrNull(item, "courseTime"),
                    textOrNull(item, "timeDesc"));
            String schoolName = firstNonBlank(textOrNull(item, "schoolName"), textOrNull(item, "collegeName"),
                    textOrNull(item, "departmentName"));
            courses.add(new IlearnCourse(
                    nullToEmpty(id),
                    nullToEmpty(classId),
                    nullToEmpty(courseId),
                    nullToEmpty(courseName),
                    nullToEmpty(teacherName),
                    nullToEmpty(termId),
                    weekTime,
                    schoolName));
        }
        return courses;
    }

    public List<IlearnRecord> listRecords(CookieManager cookieManager, String termId, String classId) {
        URI uri = URI.create(ILEARNTEC + "/coursecenter/liveAndRecord/getLiveAndRecordInfoList"
                + "?memberId=&termId=" + urlEncode(termId)
                + "&roomType=0&identity=2&liveStatus=0&submitStatus=0&weekNum=&dayNum=&timeRange=&teachClassId="
                + urlEncode(classId));
        JsonNode data = callIlearntecApiWithRecovery(cookieManager, "getLiveAndRecordInfoList", true,
                () -> getStringFollowingRedirects(cookieManager, uri,
                        Map.of("Referer", ILEARNTEC + "/coursecenter/main/index"), true));
        JsonNode list = data.has("dataList") && data.get("dataList").isArray()
                ? data.get("dataList") : (data.isArray() ? data : null);
        if (list == null) {
            return List.of();
        }
        List<IlearnRecord> records = new ArrayList<>();
        for (JsonNode item : list) {
            String id = textOrNull(item, "id");
            String resourceId = firstNonBlank(textOrNull(item, "resourceId"), textOrNull(item, "videoId"), id);
            String courseName = textOrNull(item, "courseName");
            String currentDate = firstNonBlank(textOrNull(item, "currentDate"), textOrNull(item, "liveDate"),
                    textOrNull(item, "date"));
            String currentWeek = firstNonBlank(textOrNull(item, "currentWeek"), textOrNull(item, "weekNum"),
                    textOrNull(item, "week"));
            String timeRange = firstNonBlank(textOrNull(item, "timeRange"), textOrNull(item, "section"),
                    textOrNull(item, "classTime"));
            String title = firstNonBlank(
                    textOrNull(item, "liveRecordName"),
                    textOrNull(item, "title"),
                    textOrNull(item, "videoName"),
                    textOrNull(item, "liveName"),
                    textOrNull(item, "courseTitle"),
                    textOrNull(item, "name"),
                    composeRecordTitle(courseName, currentDate, timeRange));
            String teacherName = firstNonBlank(textOrNull(item, "teacherName"), textOrNull(item, "mainTeacherName"));
            String videoTimes = firstNonBlank(textOrNull(item, "videoTimes"), textOrNull(item, "duration"),
                    textOrNull(item, "videoTime"));
            String roomName = firstNonBlank(textOrNull(item, "roomName"), textOrNull(item, "classroomName"),
                    textOrNull(item, "room"));
            records.add(new IlearnRecord(
                    nullToEmpty(id),
                    nullToEmpty(resourceId),
                    nullToEmpty(title),
                    nullToEmpty(teacherName),
                    nullToEmpty(courseName),
                    currentDate,
                    currentWeek,
                    timeRange,
                    videoTimes,
                    roomName));
        }
        return records;
    }

    private JsonNode callIlearntecApiWithRecovery(CookieManager cookieManager, String scene, boolean includeCourseCenter,
                                                  Supplier<HttpResponse<String>> requestSupplier) {
        try {
            HttpResponse<String> response = requestSupplier.get();
            return parseApiData(response, cookieManager);
        } catch (IlearnSessionExpiredException exception) {
            if (!hasValidIlearnCastgc(cookieManager)) {
                throw exception;
            }
            LOGGER.info("学在吉大 {} 收到未登录响应，持有效 CASTGC 尝试重建 ilearntec 会话 cookies={}",
                    scene, summarizeCookies(cookieManager));
            removeHostCookieByName(cookieManager, "ilearntec.jlu.edu.cn", "SESSION");
            if (includeCourseCenter) {
                getStringFollowingRedirects(cookieManager, URI.create(ILEARNTEC + "/coursecenter/main/index"),
                        Map.of(), false, true);
            }
            establishStudyCenterSession(cookieManager);
            HttpResponse<String> retryResponse = requestSupplier.get();
            return parseApiData(retryResponse, cookieManager);
        }
    }

    public VideoClassMetadata fetchVideoClassInfo(CookieManager cookieManager, String resourceId) {
        URI langUri = URI.create(ILEARNRES + "/resource-center/zhwk/selectLanguageExists?resourceId="
                + urlEncode(resourceId));
        HttpResponse<String> langResponse = getStringFollowingRedirects(cookieManager, langUri,
                Map.of("Referer", ILEARNTEC + "/"), true, true);
        int langStatus = langResponse.statusCode();
        LOGGER.info("学在吉大 selectLanguageExists path={} status={} final={} cookies={}",
                safeUrlPath(langUri), langStatus, safeUrlPath(langResponse.uri()), summarizeCookies(cookieManager));
        if (langStatus == 401 || langStatus == 403
                || (langResponse.uri() != null && isLoginRedirect(langResponse.uri()))) {
            LOGGER.warn("学在吉大 selectLanguageExists 会话失效 status={} final={} cookies={}",
                    langStatus, safeUrlPath(langResponse.uri()), summarizeCookies(cookieManager));
            throw new IlearnSessionExpiredException("学在吉大会话已过期，请重新登录");
        }

        URI infoUri = URI.create(ILEARNRES + "/resource-center/videoclass/videoClassInfo?resourceId="
                + urlEncode(resourceId));
        HttpResponse<String> infoResponse = getStringFollowingRedirects(cookieManager, infoUri,
                Map.of("Referer", ILEARNTEC + "/"), true, true);
        URI ssoLocation = extractCasSsoLocationIfUnauthenticated(infoResponse);
        if (ssoLocation != null && hasValidIlearnCastgc(cookieManager)) {
            LOGGER.info("学在吉大 videoClassInfo 返回 CAS 换票 location，执行子域换票后重试 from={} to={} cookies={}",
                    safeUrlPath(infoUri), safeUrlPath(ssoLocation), summarizeCookies(cookieManager));
            getStringFollowingRedirects(cookieManager, ssoLocation, Map.of("Referer", ILEARNTEC + "/"), false, true);
            infoResponse = getStringFollowingRedirects(cookieManager, infoUri,
                    Map.of("Referer", ILEARNTEC + "/"), true, true);
        }
        JsonNode data = parseApiData(infoResponse, cookieManager);

        JsonNode videoListNode = data.has("videoList") && data.get("videoList").isArray()
                ? data.get("videoList")
                : data.path("resourceInfo").path("videoList");
        List<String> videoUrls = new ArrayList<>();
        if (videoListNode != null && videoListNode.isArray()) {
            for (JsonNode entry : videoListNode) {
                String url;
                if (entry.isTextual()) {
                    url = entry.asText();
                } else {
                    url = firstNonBlank(
                            textOrNull(entry, "videoPath"),
                            textOrNull(entry, "videoUrl"),
                            textOrNull(entry, "url"),
                            textOrNull(entry, "playUrl"),
                            textOrNull(entry, "src"));
                }
                if (!isBlank(url)) {
                    videoUrls.add(resolveResourceUrl(url));
                }
            }
        }

        String phaseUrl = firstNonBlank(
                textOrNull(data, "phaseUrl"),
                textOrNull(data, "subtitleUrl"),
                textOrNull(data, "vttUrl"),
                textOrNull(data.path("phaseInfo"), "phaseUrl"));
        if (!isBlank(phaseUrl)) {
            phaseUrl = resolveResourceUrl(phaseUrl);
        }

        String title = firstNonBlank(
                textOrNull(data, "resourceName"),
                textOrNull(data, "title"),
                textOrNull(data, "videoName"),
                textOrNull(data, "courseName"));
        LOGGER.info("学在吉大 videoClassInfo path={} status={} final={} videoCount={} hasSubtitle={} cookies={}",
                safeUrlPath(infoUri), infoResponse.statusCode(), safeUrlPath(infoResponse.uri()),
                videoUrls.size(), !isBlank(phaseUrl), summarizeCookies(cookieManager));
        return new VideoClassMetadata(videoUrls, phaseUrl, title);
    }

    public long downloadVideo(CookieManager cookieManager, String url, Path targetFile) {
        return downloadVideo(cookieManager, url, targetFile, null);
    }

    /** 顺序整段下载，不支持 Range 时使用。progress 接收每次读到的字节数。 */
    public long downloadVideo(CookieManager cookieManager, String url, Path targetFile, LongConsumer progress) {
        OpenedVideo opened = openVideoStream(cookieManager, parseDownloadUri(url), null);
        HttpResponse<InputStream> response = opened.response();
        long contentLength = parseContentLength(response);
        if (contentLength > MAX_VIDEO_BYTES) {
            closeQuietly(response);
            throw new VideoImportException("视频超过 4GB 上限，无法导入");
        }
        try (InputStream in = response.body()) {
            return copyLimited(in, targetFile, MAX_VIDEO_BYTES, progress);
        } catch (IOException exception) {
            throw new VideoImportException("下载录播视频失败：" + exception.getMessage(), exception);
        }
    }

    /**
     * 用 Range: bytes=0-0 探测。返回 206 且 Content-Range 带总长时支持分段；
     * 否则 rangeSupported=false，调用方退回顺序下载。uri 为逐跳重定向后的最终地址。
     */
    public VideoProbe probeVideo(CookieManager cookieManager, String url) {
        OpenedVideo opened = openVideoStream(cookieManager, parseDownloadUri(url), "bytes=0-0");
        HttpResponse<InputStream> response = opened.response();
        try {
            long total = -1L;
            boolean supported = false;
            if (response.statusCode() == 206) {
                total = parseContentRangeTotal(response.headers().firstValue("content-range").orElse(""));
                supported = total > 0;
            } else {
                total = parseContentLength(response);
            }
            if (total > MAX_VIDEO_BYTES) {
                throw new VideoImportException("视频超过 4GB 上限，无法导入");
            }
            return new VideoProbe(opened.uri(), supported, supported ? total : -1L, total);
        } finally {
            closeQuietly(response);
        }
    }

    /**
     * 下载 [start, endInclusive] 字节并返回限长流，必须返回 206。
     * 调用方边读边消费，读取增量经 progress 回调上报；少给或多给字节在流内抛错。
     */
    public RangeStream fetchVideoRange(CookieManager cookieManager, URI uri, long start, long endInclusive,
                                       LongConsumer progress) {
        long expected = endInclusive - start + 1;
        OpenedVideo opened = openVideoStream(cookieManager, uri, "bytes=" + start + "-" + endInclusive);
        HttpResponse<InputStream> response = opened.response();
        if (response.statusCode() != 206) {
            closeQuietly(response);
            throw new VideoImportException("视频服务器未按 Range 返回分段（HTTP " + response.statusCode() + "）");
        }
        return new RangeStream(response.body(), expected, progress);
    }

    /** 下载 [start, endInclusive] 字节，必须返回 206 且字节数与期望一致。 */
    public byte[] fetchVideoRange(CookieManager cookieManager, URI uri, long start, long endInclusive) {
        long expected = endInclusive - start + 1;
        if (expected > Integer.MAX_VALUE) {
            throw new VideoImportException("视频分段过大，无法一次性读入内存");
        }
        try (RangeStream stream = fetchVideoRange(cookieManager, uri, start, endInclusive, null)) {
            return stream.readAllBytes();
        } catch (IOException exception) {
            throw new VideoImportException("下载录播视频分段失败：" + exception.getMessage(), exception);
        }
    }

    static long parseContentRangeTotal(String contentRange) {
        if (contentRange == null) {
            return -1L;
        }
        int slash = contentRange.lastIndexOf('/');
        if (slash < 0) {
            return -1L;
        }
        try {
            return Long.parseLong(contentRange.substring(slash + 1).strip());
        } catch (NumberFormatException exception) {
            return -1L;
        }
    }

    public record VideoProbe(URI uri, boolean rangeSupported, long totalBytes, long contentLength) {
    }

    /**
     * 限长的分段响应流：读到 expected 字节后校验不再有多余数据，
     * 提前遇到流结束则按字节数不足抛错，读取增量经 progress 回调。
     */
    public static final class RangeStream extends InputStream {

        private final InputStream in;
        private final long expected;
        private final LongConsumer progress;
        private long bytesRead;

        RangeStream(InputStream in, long expected, LongConsumer progress) {
            this.in = in;
            this.expected = expected;
            this.progress = progress;
        }

        @Override
        public int read() throws IOException {
            byte[] one = new byte[1];
            int read = read(one, 0, 1);
            return read == -1 ? -1 : one[0] & 0xff;
        }

        @Override
        public int read(byte[] buffer, int offset, int length) throws IOException {
            if (length == 0) {
                return 0;
            }
            if (bytesRead >= expected) {
                return -1;
            }
            int wanted = (int) Math.min(length, expected - bytesRead);
            int read = in.read(buffer, offset, wanted);
            if (read == -1) {
                throw new VideoImportException("视频分段长度不符：期望 " + expected + " 字节，实际 " + bytesRead);
            }
            bytesRead += read;
            if (progress != null) {
                progress.accept(read);
            }
            if (bytesRead == expected) {
                ensureNoExtra();
            }
            return read;
        }

        @Override
        public int available() throws IOException {
            return (int) Math.min(in.available(), expected - bytesRead);
        }

        @Override
        public void close() throws IOException {
            in.close();
        }

        /** 已读字节数，供调用方核对实际上传量。 */
        public long bytesRead() {
            return bytesRead;
        }

        /** 调用方按固定长度消费完流后核对；不足或多余都按失败处理。 */
        public void verifyComplete() {
            if (bytesRead != expected) {
                throw new VideoImportException("视频分段长度不符：期望 " + expected + " 字节，实际 " + bytesRead);
            }
        }

        private void ensureNoExtra() throws IOException {
            if (in.read() != -1) {
                throw new VideoImportException("视频分段长度不符：期望 " + expected + " 字节，实际 超出");
            }
        }
    }

    record OpenedVideo(HttpResponse<InputStream> response, URI uri) {
    }

    private OpenedVideo openVideoStream(CookieManager cookieManager, URI start, String rangeHeader) {
        URI current = start;
        for (int hop = 0; hop <= MAX_DOWNLOAD_REDIRECTS; hop++) {
            LOGGER.info("学在吉大视频下载 hop={} host={} path={} range={}", hop, current.getHost(), current.getPath(),
                    rangeHeader == null ? "-" : rangeHeader);
            validateDownloadUri(current);
            boolean jlu = isJluHost(current.getHost());
            Map<String, String> headers = new LinkedHashMap<>();
            headers.put("Accept", "*/*");
            if (jlu) {
                headers.put("Referer", ILEARNRES + "/");
            }
            if (rangeHeader != null) {
                headers.put("Range", rangeHeader);
            }
            HttpResponse<InputStream> response = send(cookieManager, current, "GET", null, null,
                    headers, jlu, jlu, HttpResponse.BodyHandlers.ofInputStream(), VIDEO_DOWNLOAD_TIMEOUT);

            int status = response.statusCode();
            if (isRedirect(status)) {
                String location = response.headers().firstValue("location").orElse(null);
                closeQuietly(response);
                if (isBlank(location)) {
                    throw new VideoImportException("视频下载重定向缺少目标地址");
                }
                current = resolveRedirect(current, location, "视频下载重定向地址格式无效");
                continue;
            }
            if (jlu && (isLoginRedirect(current) || (response.uri() != null && isLoginRedirect(response.uri())))) {
                closeQuietly(response);
                LOGGER.warn("学在吉大视频下载落地登录页，判定会话过期 final={} status={} cookies={}",
                        safeUrlPath(current), status, summarizeCookies(cookieManager));
                throw new IlearnSessionExpiredException("学在吉大会话已过期，请重新登录");
            }
            if (status == 401 || status == 403) {
                closeQuietly(response);
                if (jlu) {
                    LOGGER.warn("学在吉大视频下载返回 {}，判定会话过期 final={} cookies={}",
                            status, safeUrlPath(current), summarizeCookies(cookieManager));
                    throw new IlearnSessionExpiredException("学在吉大会话已过期，请重新登录");
                }
                throw new VideoImportException("视频地址拒绝访问（HTTP " + status + "）");
            }
            if (status < 200 || status >= 300) {
                closeQuietly(response);
                throw new VideoImportException("下载录播视频失败（HTTP " + status + "）");
            }

            String contentType = response.headers().firstValue("content-type").orElse("").toLowerCase(Locale.ROOT);
            if (contentType.contains("text/html")) {
                closeQuietly(response);
                if (jlu) {
                    LOGGER.warn("学在吉大视频下载返回 HTML，判定会话过期 final={} status={} cookies={}",
                            safeUrlPath(current), status, summarizeCookies(cookieManager));
                    throw new IlearnSessionExpiredException("学在吉大会话已过期，请重新登录");
                }
                throw new VideoImportException("视频地址返回了非视频页面，请稍后重试");
            }
            return new OpenedVideo(response, current);
        }
        throw new VideoImportException("视频下载重定向次数过多");
    }

    public String downloadSubtitle(CookieManager cookieManager, String url) {
        URI current = parseDownloadUri(url);
        for (int hop = 0; hop <= MAX_DOWNLOAD_REDIRECTS; hop++) {
            validateDownloadUri(current);
            boolean jlu = isJluHost(current.getHost());
            Map<String, String> headers = jlu
                    ? Map.of("Accept", "text/vtt,text/plain,*/*", "Referer", ILEARNRES + "/")
                    : Map.of("Accept", "text/vtt,text/plain,*/*");
            HttpResponse<InputStream> response = send(cookieManager, current, "GET", null, null,
                    headers, jlu, jlu, HttpResponse.BodyHandlers.ofInputStream());

            int status = response.statusCode();
            if (isRedirect(status)) {
                String location = response.headers().firstValue("location").orElse(null);
                closeQuietly(response);
                if (isBlank(location)) {
                    throw new VideoImportException("字幕下载重定向缺少目标地址");
                }
                current = resolveRedirect(current, location, "字幕下载重定向地址格式无效");
                continue;
            }
            if (status < 200 || status >= 300) {
                closeQuietly(response);
                throw new VideoImportException("下载字幕失败（HTTP " + status + "）");
            }
            long contentLength = parseContentLength(response);
            if (contentLength > MAX_SUBTITLE_BYTES) {
                closeQuietly(response);
                throw new VideoImportException("字幕文件过大");
            }
            try (InputStream in = response.body()) {
                return readLimitedUtf8(in, MAX_SUBTITLE_BYTES);
            } catch (IOException exception) {
                throw new VideoImportException("读取字幕内容失败", exception);
            }
        }
        throw new VideoImportException("字幕下载重定向次数过多");
    }

    void validateDownloadUri(URI uri) {
        if (uri == null) {
            throw new VideoImportException("下载地址无效");
        }
        String scheme = uri.getScheme();
        if (!"http".equalsIgnoreCase(scheme) && !"https".equalsIgnoreCase(scheme)) {
            throw new VideoImportException("下载地址仅支持 http 或 https 协议");
        }
        if (uri.getUserInfo() != null) {
            throw new VideoImportException("下载地址不能包含账号信息");
        }
        String host = normalizeHost(uri.getHost());
        if (host.isEmpty()) {
            throw new VideoImportException("下载地址缺少有效主机名");
        }
        InetAddress[] addresses;
        try {
            addresses = resolver.resolve(host);
        } catch (UnknownHostException exception) {
            throw new VideoImportException("下载地址域名解析失败：" + host, exception);
        }
        if (addresses == null || addresses.length == 0) {
            throw new VideoImportException("下载地址域名解析失败：" + host);
        }
        boolean allowCampusPrivate = isJluHost(host);
        for (InetAddress address : addresses) {
            if (isBlockedAddress(address, allowCampusPrivate)) {
                String literal = address.getHostAddress();
                LOGGER.warn("学在吉大下载地址被拦截 host={} ip={} jluHost={}", host, literal, allowCampusPrivate);
                throw new VideoImportException("下载地址指向内网或保留地址，已拒绝访问（host=" + host
                        + ", ip=" + literal + "）");
            }
        }
    }

    static boolean isJluHost(String host) {
        String normalized = normalizeHost(host);
        return normalized.equals("jlu.edu.cn") || normalized.endsWith(".jlu.edu.cn");
    }

    static boolean isBlockedAddress(InetAddress address) {
        return isBlockedAddress(address, false);
    }

    /** allowCampusPrivate 为真时放行校园私网段（site-local、100.64.0.0/10、fc00::/7），其余保留段仍拦截。 */
    static boolean isBlockedAddress(InetAddress address, boolean allowCampusPrivate) {
        if (address.isAnyLocalAddress() || address.isLoopbackAddress() || address.isLinkLocalAddress()
                || address.isMulticastAddress()) {
            return true;
        }
        if (address.isSiteLocalAddress()) {
            return !allowCampusPrivate;
        }
        byte[] bytes = address.getAddress();
        if (address instanceof Inet4Address && bytes.length == 4) {
            int b0 = bytes[0] & 0xff;
            int b1 = bytes[1] & 0xff;
            int b2 = bytes[2] & 0xff;
            if (b0 == 0) {
                return true; // 0.0.0.0/8
            }
            if (b0 == 100 && (b1 & 0xc0) == 64) {
                return !allowCampusPrivate; // 100.64.0.0/10 CGNAT
            }
            if (b0 == 192 && b1 == 0 && (b2 == 0 || b2 == 2)) {
                return true; // 192.0.0.0/24, 192.0.2.0/24
            }
            if (b0 == 198 && (b1 == 18 || b1 == 19)) {
                // 198.18.0.0/15：本机代理 fake-ip 段，仅对 jlu.edu.cn 主机放行；请求按域名发出，由代理解析真实地址。
                return !allowCampusPrivate;
            }
            if (b0 == 198 && b1 == 51 && b2 == 100) {
                return true; // 198.51.100.0/24
            }
            if (b0 == 203 && b1 == 0 && b2 == 113) {
                return true; // 203.0.113.0/24
            }
            if (b0 >= 240) {
                return true; // 240.0.0.0/4 & 255.255.255.255
            }
            return false;
        }
        return address instanceof Inet6Address && bytes.length == 16 && (bytes[0] & 0xfe) == 0xfc
                && !allowCampusPrivate;
    }

    private HttpResponse<String> postJsonCheckingSession(CookieManager cookieManager, URI uri) {
        HttpResponse<String> response = send(cookieManager, uri, "POST", "", "text/plain; charset=UTF-8",
                Map.of("Referer", ILEARNTEC + "/studycenter/platform/main/index"),
                true, true, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        if (isRedirect(response.statusCode())) {
            String location = response.headers().firstValue("location").orElse("");
            URI next = uri.resolve(location.strip());
            if (isIlearnCasSsoRedirect(next) && hasValidIlearnCastgc(cookieManager)) {
                LOGGER.info("学在吉大 POST 触发子域 CAS 换票 from={} status={} to={} cookies={}",
                        safeUrlPath(uri), response.statusCode(), safeUrlPath(next), summarizeCookies(cookieManager));
                getStringFollowingRedirects(cookieManager, next, Map.of(), false, true);
                response = send(cookieManager, uri, "POST", "", "text/plain; charset=UTF-8",
                        Map.of("Referer", ILEARNTEC + "/studycenter/platform/main/index"),
                        true, true, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
                if (isRedirect(response.statusCode())) {
                    String retryLocation = response.headers().firstValue("location").orElse("");
                    URI retryNext = uri.resolve(retryLocation.strip());
                    if (isLoginRedirect(retryNext)) {
                        LOGGER.warn("学在吉大 POST 换票重试后仍重定向至登录页 from={} status={} to={} cookies={}",
                                safeUrlPath(uri), response.statusCode(), safeUrlPath(retryNext), summarizeCookies(cookieManager));
                        throw new IlearnSessionExpiredException("学在吉大会话已过期，请重新登录");
                    }
                    return getStringFollowingRedirects(cookieManager, retryNext, Map.of(), true);
                }
                return response;
            }
            if (isLoginRedirect(next)) {
                LOGGER.warn("学在吉大 POST 重定向至登录页，判定会话过期 from={} status={} to={} cookies={}",
                        safeUrlPath(uri), response.statusCode(), safeUrlPath(next), summarizeCookies(cookieManager));
                throw new IlearnSessionExpiredException("学在吉大会话已过期，请重新登录");
            }
            return getStringFollowingRedirects(cookieManager, next, Map.of(), true);
        }
        return response;
    }

    private HttpResponse<String> getStringFollowingRedirects(CookieManager cookieManager, URI startUri,
                                                             Map<String, String> headers,
                                                             boolean detectSessionExpiry) {
        return getStringFollowingRedirects(cookieManager, startUri, headers, detectSessionExpiry, false);
    }

    private HttpResponse<String> getStringFollowingRedirects(CookieManager cookieManager, URI startUri,
                                                             Map<String, String> headers,
                                                             boolean detectSessionExpiry,
                                                             boolean logRedirects) {
        URI current = startUri;
        int casSsoHops = 0;
        for (int hop = 0; hop <= MAX_REDIRECTS; hop++) {
            HttpResponse<String> response = send(cookieManager, current, "GET", null, null, headers,
                    true, true, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (!isRedirect(response.statusCode())) {
                return response;
            }
            String location = response.headers().firstValue("location").orElse(null);
            if (isBlank(location)) {
                return response;
            }
            URI next = current.resolve(location.strip());
            if (detectSessionExpiry && isLoginRedirect(next)) {
                if (isIlearnCasSsoRedirect(next) && hasValidIlearnCastgc(cookieManager) && casSsoHops < MAX_CAS_SSO_HOPS) {
                    casSsoHops++;
                    LOGGER.info("学在吉大子域 CAS 换票重定向 from={} status={} to={} casHop={}/{} cookies={}",
                            safeUrlPath(current), response.statusCode(), safeUrlPath(next),
                            casSsoHops, MAX_CAS_SSO_HOPS, summarizeCookies(cookieManager));
                } else {
                    LOGGER.warn("学在吉大请求重定向至登录页，判定会话过期 from={} status={} to={} casHops={} hasCastgc={} cookies={}",
                            safeUrlPath(current), response.statusCode(), safeUrlPath(next),
                            casSsoHops, hasValidIlearnCastgc(cookieManager), summarizeCookies(cookieManager));
                    throw new IlearnSessionExpiredException("学在吉大会话已过期，请重新登录");
                }
            } else if (logRedirects) {
                LOGGER.info("学在吉大 SSO 重定向 from={} status={} to={} cookies={}",
                        safeUrlPath(current), response.statusCode(), safeUrlPath(next), summarizeCookies(cookieManager));
            }
            current = next;
        }
        throw new VideoImportException("学在吉大请求重定向次数过多");
    }

    private HttpResponse<String> getStringFollowingJluRedirects(CookieManager cookieManager, URI startUri) {
        URI current = startUri;
        for (int hop = 0; hop <= MAX_REDIRECTS; hop++) {
            if (!isAllowedJluRedirectUri(current)) {
                LOGGER.warn("学在吉大扫码回调重定向地址域名受限，已拒绝跳转 host={} path={} cookies={}",
                        current == null ? "-" : current.getHost(), safeUrlPath(current), summarizeCookies(cookieManager));
                return null;
            }
            HttpResponse<String> response = send(cookieManager, current, "GET", null, null, Map.of(),
                    true, true, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (!isRedirect(response.statusCode())) {
                return response;
            }
            String location = response.headers().firstValue("location").orElse(null);
            if (isBlank(location)) {
                return response;
            }
            URI next;
            try {
                next = current.resolve(location.strip());
            } catch (IllegalArgumentException exception) {
                LOGGER.warn("学在吉大扫码回调重定向地址格式无效 from={} status={} cookies={}",
                        safeUrlPath(current), response.statusCode(), summarizeCookies(cookieManager));
                return null;
            }
            LOGGER.info("学在吉大扫码回调重定向 from={} status={} to={} cookies={}",
                    safeUrlPath(current), response.statusCode(), safeUrlPath(next), summarizeCookies(cookieManager));
            current = next;
        }
        throw new VideoImportException("学在吉大扫码回调重定向次数过多");
    }

    private static URI parseAndValidateJluRedirect(URI baseUri, String rawUrl, CookieManager cookieManager) {
        try {
            URI parsed = new URI(rawUrl.strip());
            URI resolved = parsed.isAbsolute() ? parsed : baseUri.resolve(parsed);
            if (!isAllowedJluRedirectUri(resolved)) {
                LOGGER.warn("学在吉大扫码回调地址域名受限，已拒绝跳转 host={} path={} cookies={}",
                        resolved.getHost(), safeUrlPath(resolved), summarizeCookies(cookieManager));
                return null;
            }
            return resolved;
        } catch (URISyntaxException | IllegalArgumentException exception) {
            LOGGER.warn("学在吉大扫码回调地址格式无效，已拒绝跳转 cookies={}", summarizeCookies(cookieManager));
            return null;
        }
    }

    private static boolean isAllowedJluRedirectUri(URI uri) {
        if (uri == null) {
            return false;
        }
        String scheme = uri.getScheme();
        if (!"http".equalsIgnoreCase(scheme) && !"https".equalsIgnoreCase(scheme)) {
            return false;
        }
        if (uri.getUserInfo() != null || uri.getRawUserInfo() != null) {
            return false;
        }
        return isJluHost(uri.getHost());
    }

    private HttpResponse<String> postFormFollowingRedirects(CookieManager cookieManager, URI uri,
                                                            Map<String, String> form,
                                                            Map<String, String> headers) {
        HttpResponse<String> response = send(cookieManager, uri, "POST", encodeForm(form),
                "application/x-www-form-urlencoded", headers,
                true, true, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        if (!isRedirect(response.statusCode())) {
            return response;
        }
        String location = response.headers().firstValue("location").orElse(null);
        if (isBlank(location)) {
            return response;
        }
        return getStringFollowingRedirects(cookieManager, uri.resolve(location.strip()), Map.of(), false);
    }

    private <T> HttpResponse<T> send(CookieManager cookieManager, URI uri, String method, String body,
                                     String contentType, Map<String, String> extraHeaders,
                                     boolean attachCookies, boolean storeCookies,
                                     HttpResponse.BodyHandler<T> bodyHandler) {
        return send(cookieManager, uri, method, body, contentType, extraHeaders,
                attachCookies, storeCookies, bodyHandler, DEFAULT_REQUEST_TIMEOUT);
    }

    private <T> HttpResponse<T> send(CookieManager cookieManager, URI uri, String method, String body,
                                     String contentType, Map<String, String> extraHeaders,
                                     boolean attachCookies, boolean storeCookies,
                                     HttpResponse.BodyHandler<T> bodyHandler, Duration timeout) {
        HttpRequest.Builder builder = HttpRequest.newBuilder(uri)
                .timeout(timeout)
                .header("User-Agent", USER_AGENT);
        if (contentType != null) {
            builder.header("Content-Type", contentType);
        }
        boolean hasAcceptHeader = false;
        if (extraHeaders != null) {
            for (Map.Entry<String, String> entry : extraHeaders.entrySet()) {
                builder.header(entry.getKey(), entry.getValue());
                if ("accept".equalsIgnoreCase(entry.getKey())) {
                    hasAcceptHeader = true;
                }
            }
        }
        if (!hasAcceptHeader) {
            builder.header("Accept", "*/*");
        }
        if (attachCookies && cookieManager != null) {
            String cookieHeader = buildCookieHeader(cookieManager, uri);
            if (!cookieHeader.isEmpty()) {
                builder.header("Cookie", cookieHeader);
            }
        }
        if ("POST".equalsIgnoreCase(method)) {
            builder.POST(HttpRequest.BodyPublishers.ofString(body == null ? "" : body, StandardCharsets.UTF_8));
        } else {
            builder.GET();
        }

        HttpResponse<T> response;
        try {
            response = httpClient.send(builder.build(), bodyHandler);
        } catch (IOException exception) {
            throw new VideoImportException("连接学在吉大服务失败，请检查校园网连接或稍后重试", exception);
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new VideoImportException("学在吉大请求被中断，请重试", exception);
        }

        if (storeCookies && cookieManager != null) {
            try {
                cookieManager.put(uri, response.headers().map());
            } catch (IOException ignored) {
                // CookieManager 内存存储不会抛出网络异常。
            }
        }
        return response;
    }

    private JsonNode parseApiData(HttpResponse<String> response, CookieManager cookieManager) {
        checkRawSessionExpiry(response, cookieManager);
        String body = response.body();
        if (isBlank(body)) {
            LOGGER.warn("学在吉大接口返回空响应体，判定会话过期 path={} status={} cookies={}",
                    safeUrlPath(response.uri()), response.statusCode(), summarizeCookies(cookieManager));
            throw new IlearnSessionExpiredException("学在吉大会话已过期，请重新登录");
        }
        JsonNode root;
        try {
            root = objectMapper.readTree(body);
        } catch (JsonProcessingException exception) {
            LOGGER.warn("学在吉大接口返回非 JSON，判定会话过期 path={} status={} cookies={}",
                    safeUrlPath(response.uri()), response.statusCode(), summarizeCookies(cookieManager));
            throw new IlearnSessionExpiredException("学在吉大返回非预期响应，会话可能已过期，请重新登录", exception);
        }
        JsonNode data = root.get("data");
        if (data == null || data.isNull()) {
            String code = firstNonBlank(textOrNull(root, "code"), textOrNull(root, "status"));
            String message = firstNonBlank(textOrNull(root, "msg"), textOrNull(root, "message"));
            String location = textOrNull(root, "location");
            if (isSessionExpiredPayload(code, message, location)) {
                LOGGER.warn("学在吉大接口返回未登录载荷 path={} status={} code={} msg={} cookies={}",
                        safeUrlPath(response.uri()), response.statusCode(), code, message, summarizeCookies(cookieManager));
                throw new IlearnSessionExpiredException("学在吉大会话已过期，请重新登录");
            }
            if (!isBlank(message)) {
                throw new VideoImportException("学在吉大接口返回异常：" + message);
            }
            LOGGER.warn("学在吉大接口 data 为空且无明确消息，判定会话过期 path={} status={} code={} cookies={}",
                    safeUrlPath(response.uri()), response.statusCode(), code, summarizeCookies(cookieManager));
            throw new IlearnSessionExpiredException("学在吉大会话已过期，请重新登录");
        }
        return data;
    }

    private URI extractCasSsoLocationIfUnauthenticated(HttpResponse<String> response) {
        int status = response.statusCode();
        if (status < 200 || status >= 300) {
            return null;
        }
        String body = response.body();
        if (isBlank(body) || body.stripLeading().startsWith("<")) {
            return null;
        }
        try {
            JsonNode root = objectMapper.readTree(body);
            JsonNode data = root.get("data");
            if (data != null && !data.isNull()) {
                return null;
            }
            String location = textOrNull(root, "location");
            if (isBlank(location)) {
                return null;
            }
            URI locationUri = new URI(location.strip());
            return isIlearnCasSsoRedirect(locationUri) ? locationUri : null;
        } catch (JsonProcessingException | URISyntaxException exception) {
            return null;
        }
    }

    private void checkRawSessionExpiry(HttpResponse<String> response, CookieManager cookieManager) {
        int status = response.statusCode();
        if (status == 401 || status == 403) {
            LOGGER.warn("学在吉大接口返回 HTTP {}，判定会话过期 path={} cookies={}",
                    status, safeUrlPath(response.uri()), summarizeCookies(cookieManager));
            throw new IlearnSessionExpiredException("学在吉大会话已过期，请重新登录");
        }
        if (response.uri() != null && isLoginRedirect(response.uri())) {
            LOGGER.warn("学在吉大接口落地登录页，判定会话过期 path={} status={} cookies={}",
                    safeUrlPath(response.uri()), status, summarizeCookies(cookieManager));
            throw new IlearnSessionExpiredException("学在吉大会话已过期，请重新登录");
        }
        String contentType = response.headers().firstValue("content-type").orElse("").toLowerCase(Locale.ROOT);
        String body = response.body() == null ? "" : response.body().stripLeading();
        if (contentType.contains("text/html") || body.startsWith("<")) {
            LOGGER.warn("学在吉大接口返回 HTML 页面，判定会话过期 path={} status={} cookies={}",
                    safeUrlPath(response.uri()), status, summarizeCookies(cookieManager));
            throw new IlearnSessionExpiredException("学在吉大会话已过期，请重新登录");
        }
        if (status < 200 || status >= 300) {
            throw new VideoImportException("学在吉大接口请求失败（HTTP " + status + "）");
        }
    }

    private JsonNode parseJsonp(String body) {
        if (isBlank(body)) {
            throw new VideoImportException("学在吉大单点登录返回空响应");
        }
        String trimmed = body.strip();
        String json = trimmed;
        if (!trimmed.startsWith("{")) {
            int open = trimmed.indexOf('(');
            int close = trimmed.lastIndexOf(')');
            if (open < 0 || close <= open) {
                throw new VideoImportException("学在吉大单点登录响应格式异常");
            }
            json = trimmed.substring(open + 1, close).strip();
        }
        try {
            return objectMapper.readTree(json);
        } catch (JsonProcessingException exception) {
            throw new VideoImportException("学在吉大单点登录响应解析失败", exception);
        }
    }

    private static boolean isSessionExpiredPayload(String code, String message, String location) {
        if (code != null && (code.equals("401") || code.equals("403") || code.equals("-1")
                || code.equals("4001") || code.equals("5101"))) {
            return true;
        }
        if (!isBlank(location)) {
            try {
                if (isLoginRedirect(new URI(location.strip()))) {
                    return true;
                }
            } catch (URISyntaxException ignored) {
                // 忽略格式异常的 location 字段。
            }
        }
        if (message == null) {
            return false;
        }
        String lower = message.toLowerCase(Locale.ROOT);
        for (String keyword : SESSION_EXPIRED_KEYWORDS) {
            if (lower.contains(keyword)) {
                return true;
            }
        }
        return false;
    }

    private static boolean isLoginRedirect(URI uri) {
        String host = normalizeHost(uri.getHost());
        String path = uri.getPath() == null ? "" : uri.getPath().toLowerCase(Locale.ROOT);
        return host.equals("cas.jlu.edu.cn")
                || path.contains("/tpass/login")
                || path.contains("/cas-server/login")
                || path.contains("/thirdlogin/");
    }

    static boolean isIlearnCasSsoRedirect(URI uri) {
        if (uri == null) {
            return false;
        }
        String host = normalizeHost(uri.getHost());
        String path = uri.getPath() == null ? "" : uri.getPath().toLowerCase(Locale.ROOT);
        return "ilearn.jlu.edu.cn".equals(host) && path.contains("/cas-server/login");
    }

    static boolean hasValidIlearnCastgc(CookieManager cookieManager) {
        if (cookieManager == null) {
            return false;
        }
        for (HttpCookie cookie : cookieManager.getCookieStore().getCookies()) {
            if (cookie.hasExpired() || isBlank(cookie.getValue())) {
                continue;
            }
            if (!"CASTGC".equalsIgnoreCase(cookie.getName())) {
                continue;
            }
            String domain = normalizeHost(cookie.getDomain());
            if (domain.startsWith(".")) {
                domain = domain.substring(1);
            }
            if ("ilearn.jlu.edu.cn".equals(domain)) {
                return true;
            }
        }
        return false;
    }

    private static boolean containsWrongPassword(String html) {
        for (String keyword : WRONG_PASSWORD_KEYWORDS) {
            if (html.contains(keyword)) {
                return true;
            }
        }
        return false;
    }

    private static boolean isWechatChallenge(String html) {
        return RECHECK_INDICATOR.matcher(html).find();
    }

    static String extractInputById(String html, String targetId) {
        return extractInput(html, targetId, false);
    }

    static String extractInputByNameOrId(String html, String target) {
        return extractInput(html, target, true);
    }

    private static String extractInput(String html, String target, boolean allowName) {
        if (isBlank(html)) {
            return null;
        }
        Matcher inputMatcher = INPUT_TAG.matcher(html);
        while (inputMatcher.find()) {
            String tag = inputMatcher.group();
            String id = null;
            String name = null;
            String value = null;
            Matcher attrMatcher = HTML_ATTR.matcher(tag);
            while (attrMatcher.find()) {
                String attrName = attrMatcher.group(1).toLowerCase(Locale.ROOT);
                String attrValue = firstNonNull(attrMatcher.group(2), attrMatcher.group(3), attrMatcher.group(4));
                if ("id".equals(attrName)) {
                    id = attrValue;
                } else if ("name".equals(attrName)) {
                    name = attrValue;
                } else if ("value".equals(attrName)) {
                    value = decodeHtmlEntities(attrValue);
                }
            }
            if (target.equalsIgnoreCase(id) || (allowName && target.equalsIgnoreCase(name))) {
                return value;
            }
        }
        return null;
    }

    private static String buildCookieHeader(CookieManager cookieManager, URI uri) {
        List<HttpCookie> cookies = cookieManager.getCookieStore().get(uri);
        if (cookies == null || cookies.isEmpty()) {
            return "";
        }
        String requestPath = uri.getPath();
        Map<CookieKey, HttpCookie> deduplicated = new LinkedHashMap<>();
        for (HttpCookie cookie : cookies) {
            if (cookie.hasExpired() || isBlank(cookie.getName()) || !pathMatches(requestPath, cookie.getPath())) {
                continue;
            }
            CookieKey key = new CookieKey(
                    cookie.getName(),
                    normalizeHost(cookie.getDomain()),
                    normalizeCookiePath(cookie.getPath()));
            deduplicated.put(key, cookie);
        }
        if (deduplicated.isEmpty()) {
            return "";
        }
        List<Map.Entry<CookieKey, HttpCookie>> sorted = new ArrayList<>(deduplicated.entrySet());
        sorted.sort(Comparator.comparingInt(
                (Map.Entry<CookieKey, HttpCookie> entry) -> entry.getKey().path().length()).reversed());
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<CookieKey, HttpCookie> entry : sorted) {
            HttpCookie cookie = entry.getValue();
            if (!sb.isEmpty()) {
                sb.append("; ");
            }
            sb.append(cookie.getName()).append('=').append(cookie.getValue() == null ? "" : cookie.getValue());
        }
        return sb.toString();
    }

    private static String normalizeCookiePath(String path) {
        return isBlank(path) ? "/" : path.strip();
    }

    private static String safeUrlPath(URI uri) {
        if (uri == null) {
            return "-";
        }
        String host = uri.getHost() == null ? "" : uri.getHost();
        String path = uri.getPath() == null || uri.getPath().isEmpty() ? "/" : uri.getPath();
        return host + path;
    }

    private static String summarizeCookies(CookieManager cookieManager) {
        if (cookieManager == null) {
            return "[]";
        }
        List<String> items = new ArrayList<>();
        for (HttpCookie cookie : cookieManager.getCookieStore().getCookies()) {
            if (!cookie.hasExpired() && !isBlank(cookie.getName())) {
                items.add(cookie.getName() + "@" + normalizeHost(cookie.getDomain())
                        + ":" + normalizeCookiePath(cookie.getPath()));
            }
        }
        return items.toString();
    }

    private record CookieKey(String name, String domain, String path) {
    }

    private static boolean pathMatches(String requestPath, String cookiePath) {
        if (cookiePath == null || cookiePath.isEmpty() || "/".equals(cookiePath)) {
            return true;
        }
        String path = (requestPath == null || requestPath.isEmpty()) ? "/" : requestPath;
        if (path.equals(cookiePath)) {
            return true;
        }
        return cookiePath.endsWith("/")
                ? path.startsWith(cookiePath)
                : path.startsWith(cookiePath + "/");
    }

    private static URI resolveRedirect(URI current, String location, String errorMessage) {
        try {
            return current.resolve(location.strip());
        } catch (IllegalArgumentException exception) {
            throw new VideoImportException(errorMessage, exception);
        }
    }

    private static void removeCookieByName(CookieManager cookieManager, String name) {
        List<HttpCookie> existing = new ArrayList<>(cookieManager.getCookieStore().getCookies());
        for (HttpCookie cookie : existing) {
            if (name.equalsIgnoreCase(cookie.getName())) {
                cookieManager.getCookieStore().remove(null, cookie);
            }
        }
    }

    private static void removeHostCookieByName(CookieManager cookieManager, String targetHost, String name) {
        String normalizedTarget = normalizeHost(targetHost);
        List<HttpCookie> existing = new ArrayList<>(cookieManager.getCookieStore().getCookies());
        for (HttpCookie cookie : existing) {
            String domain = normalizeHost(cookie.getDomain());
            if (domain.startsWith(".")) {
                domain = domain.substring(1);
            }
            if (name.equalsIgnoreCase(cookie.getName()) && domain.equals(normalizedTarget)) {
                cookieManager.getCookieStore().remove(null, cookie);
            }
        }
    }

    private static String summarizeBodySnippet(String body) {
        if (body == null || body.isBlank()) {
            return "<empty>";
        }
        String collapsed = body.replace('\r', ' ').replace('\n', ' ').replaceAll("\\s+", " ").strip();
        return collapsed.length() <= 240 ? collapsed : collapsed.substring(0, 240) + "...";
    }

    private static String extractCookieValue(HttpResponse<?> response, CookieManager cookieManager, String name) {
        for (String header : response.headers().allValues("set-cookie")) {
            try {
                for (HttpCookie cookie : HttpCookie.parse(header)) {
                    if (name.equalsIgnoreCase(cookie.getName())) {
                        return cookie.getValue();
                    }
                }
            } catch (IllegalArgumentException ignored) {
                // 忽略格式异常的单个 Set-Cookie 头。
            }
        }
        for (HttpCookie cookie : cookieManager.getCookieStore().getCookies()) {
            if (name.equalsIgnoreCase(cookie.getName()) && !cookie.hasExpired()) {
                return cookie.getValue();
            }
        }
        return null;
    }

    private static URI parseDownloadUri(String url) {
        if (isBlank(url)) {
            throw new VideoImportException("下载地址为空");
        }
        try {
            return new URI(url.strip());
        } catch (URISyntaxException exception) {
            throw new VideoImportException("下载地址格式无效", exception);
        }
    }

    private static String resolveResourceUrl(String url) {
        String trimmed = url.strip();
        if (trimmed.startsWith("http://") || trimmed.startsWith("https://")) {
            return trimmed;
        }
        if (trimmed.startsWith("//")) {
            return "https:" + trimmed;
        }
        return URI.create(ILEARNRES + "/").resolve(trimmed).toString();
    }

    private static long copyLimited(InputStream in, Path target, long maxBytes, LongConsumer progress) throws IOException {
        long total = 0;
        byte[] buffer = new byte[64 * 1024];
        try (var out = Files.newOutputStream(target)) {
            int read;
            while ((read = in.read(buffer)) != -1) {
                total += read;
                if (total > maxBytes) {
                    throw new VideoImportException("视频超过 4GB 上限，无法导入");
                }
                out.write(buffer, 0, read);
                if (progress != null) {
                    progress.accept(read);
                }
            }
        }
        return total;
    }

    private static String readLimitedUtf8(InputStream in, int maxBytes) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buffer = new byte[8192];
        int total = 0;
        int read;
        while ((read = in.read(buffer)) != -1) {
            total += read;
            if (total > maxBytes) {
                throw new VideoImportException("字幕文件过大");
            }
            out.write(buffer, 0, read);
        }
        return out.toString(StandardCharsets.UTF_8);
    }

    private static long parseContentLength(HttpResponse<?> response) {
        String value = response.headers().firstValue("content-length").orElse("");
        try {
            return Long.parseLong(value.strip());
        } catch (NumberFormatException exception) {
            return -1L;
        }
    }

    private static void closeQuietly(HttpResponse<InputStream> response) {
        try {
            if (response.body() != null) {
                response.body().close();
            }
        } catch (IOException ignored) {
            // 连接由客户端回收。
        }
    }

    private static String casLoginUrl() {
        return CAS_BASE + "/login?service=" + urlEncode(CAS_SERVICE);
    }

    private static String encodeForm(Map<String, String> fields) {
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<String, String> entry : fields.entrySet()) {
            if (!sb.isEmpty()) {
                sb.append('&');
            }
            sb.append(urlEncode(entry.getKey())).append('=').append(urlEncode(entry.getValue()));
        }
        return sb.toString();
    }

    private static String urlEncode(String value) {
        return URLEncoder.encode(value == null ? "" : value, StandardCharsets.UTF_8);
    }

    private static String decodeUrlQuietly(String value) {
        try {
            return URLDecoder.decode(value, StandardCharsets.UTF_8);
        } catch (IllegalArgumentException exception) {
            return value;
        }
    }

    private static String decodeHtmlEntities(String value) {
        if (value == null) {
            return null;
        }
        return value.replace("&amp;", "&")
                .replace("&quot;", "\"")
                .replace("&#39;", "'")
                .replace("&apos;", "'")
                .replace("&lt;", "<")
                .replace("&gt;", ">");
    }

    private static String normalizeHost(String host) {
        if (host == null) {
            return "";
        }
        String normalized = host.strip().toLowerCase(Locale.ROOT);
        while (normalized.endsWith(".")) {
            normalized = normalized.substring(0, normalized.length() - 1);
        }
        return normalized;
    }

    private static boolean isRedirect(int status) {
        return status == 301 || status == 302 || status == 303 || status == 307 || status == 308;
    }

    private static String textOrNull(JsonNode node, String field) {
        if (node == null || !node.has(field)) {
            return null;
        }
        JsonNode value = node.get(field);
        if (value == null || value.isNull()) {
            return null;
        }
        String text = value.asText();
        return text == null || text.isBlank() ? null : text.strip();
    }

    private static boolean parseBoolean(JsonNode node, String field) {
        if (node == null || !node.has(field)) {
            return false;
        }
        JsonNode value = node.get(field);
        if (value == null || value.isNull()) {
            return false;
        }
        if (value.isBoolean()) {
            return value.asBoolean();
        }
        if (value.isNumber()) {
            return value.asInt() == 1;
        }
        String text = value.asText("").strip();
        return "true".equalsIgnoreCase(text) || "1".equals(text);
    }

    private static String composeRecordTitle(String courseName, String currentDate, String timeRange) {
        List<String> parts = new ArrayList<>();
        if (!isBlank(courseName)) {
            parts.add(courseName);
        }
        if (!isBlank(currentDate)) {
            parts.add(currentDate);
        }
        if (!isBlank(timeRange)) {
            parts.add(timeRange);
        }
        return parts.isEmpty() ? null : String.join(" ", parts);
    }

    private static String firstNonNull(String... values) {
        for (String value : values) {
            if (value != null) {
                return value;
            }
        }
        return null;
    }

    private static String firstNonBlank(String... values) {
        for (String value : values) {
            if (!isBlank(value)) {
                return value.strip();
            }
        }
        return null;
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }

    private static String nullToEmpty(String value) {
        return value == null ? "" : value;
    }

    public record CasLoginStep(
            Outcome outcome,
            String message,
            String casUsername,
            String casPassword,
            String lt,
            String execution,
            String eventId
    ) {
        public enum Outcome {
            TRANSIT_READY,
            NEED_WECHAT_CODE,
            QR_PENDING,
            WRONG_PASSWORD,
            WRONG_CODE,
            SESSION_EXPIRED,
            FAILED
        }
    }

    public record VideoClassMetadata(
            List<String> videoUrls,
            String phaseUrl,
            String title
    ) {
    }
}
