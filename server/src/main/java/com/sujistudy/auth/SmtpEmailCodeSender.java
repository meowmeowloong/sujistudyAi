package com.sujistudy.auth;

import com.sujistudy.auth.RegistrationService.RegistrationException;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;
import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@Component
class SmtpEmailCodeSender {
    private static final int IO_TIMEOUT_MILLIS = 5_000;
    private static final Pattern REPLY_LINE = Pattern.compile("([0-9]{3})(?:([- ])(.*))?");
    private static final Base64.Encoder BASE64 = Base64.getEncoder();
    private static final Base64.Encoder MIME_BASE64 = Base64.getMimeEncoder(76, new byte[]{'\r', '\n'});

    private final String host;
    private final int port;
    private final String username;
    private final String password;
    private final String from;
    private final boolean implicitTls;
    private final boolean validTlsSetting;

    SmtpEmailCodeSender(String host, int port, String username, String password, String from, boolean implicitTls) {
        this(host, Integer.toString(port), username, password, from, Boolean.toString(implicitTls));
    }

    @Autowired
    SmtpEmailCodeSender(@Value("${SUJISTUDY_SMTP_HOST:}") String host,
                        @Value("${SUJISTUDY_SMTP_PORT:}") String port,
                        @Value("${SUJISTUDY_SMTP_USERNAME:}") String username,
                        @Value("${SUJISTUDY_SMTP_PASSWORD:}") String password,
                        @Value("${SUJISTUDY_SMTP_FROM:}") String from,
                        @Value("${SUJISTUDY_SMTP_SSL:true}") String ssl) {
        this.host = host.strip();
        this.username = username;
        this.password = password;
        this.from = from.strip();
        String tlsSetting = ssl.strip();
        this.implicitTls = tlsSetting.isEmpty() || "true".equalsIgnoreCase(tlsSetting);
        this.validTlsSetting = implicitTls || "false".equalsIgnoreCase(tlsSetting);
        this.port = parsePort(port);
    }

    private int parsePort(String value) {
        try {
            int configured = value.isBlank() ? 0 : Integer.parseInt(value.strip());
            return configured == 0 ? (implicitTls ? 465 : 587) : configured;
        } catch (NumberFormatException exception) {
            return -1;
        }
    }

    void validateConfiguration() {
        if (!validTlsSetting || port < 1 || port > 65_535 || !isValidHost()
                || !AuthConfigService.isValidSmtpEmailSyntax(from) || username.isBlank() != password.isBlank()) {
            throw new RegistrationException(HttpStatus.SERVICE_UNAVAILABLE, "邮件服务配置不完整或无效，请联系管理员");
        }
    }

    private boolean isValidHost() {
        try {
            return new URI("smtp", null, host, -1, null, null, null).getHost() != null;
        } catch (URISyntaxException exception) {
            return false;
        }
    }

    void send(String recipient, String code) {
        validateConfiguration();
        if (!AuthConfigService.isValidSmtpEmailSyntax(recipient)) {
            throw new RegistrationException(HttpStatus.BAD_REQUEST, "邮箱格式无效");
        }

        try (Socket connection = new Socket()) {
            connection.connect(new InetSocketAddress(host, port), IO_TIMEOUT_MILLIS);
            connection.setSoTimeout(IO_TIMEOUT_MILLIS);
            if (!implicitTls) {
                var plain = new SmtpSession(connection);
                plain.expect(220);
                plain.command("EHLO localhost", 250);
                plain.command("STARTTLS", 220);
            }
            try (SSLSocket tls = secure(connection)) {
                var session = new SmtpSession(tls);
                if (implicitTls) {
                    session.expect(220);
                }
                Reply capabilities = session.command("EHLO localhost", 250);
                authenticate(session, capabilities);
                session.command("MAIL FROM:<" + from + ">", 250);
                session.command("RCPT TO:<" + recipient + ">", 250, 251);
                session.command("DATA", 354);
                session.command(message(recipient, code) + "\r\n.", 250);
                session.quit();
            }
        } catch (AuthenticationFailure exception) {
            throw new RegistrationException(HttpStatus.SERVICE_UNAVAILABLE, "邮件服务身份验证失败，请联系管理员");
        } catch (IOException | IllegalArgumentException exception) {
            throw new RegistrationException(HttpStatus.SERVICE_UNAVAILABLE, "邮箱验证码发送失败，请稍后再试");
        }
    }

    private SSLSocket secure(Socket connection) throws IOException {
        SSLSocketFactory factory = (SSLSocketFactory) SSLSocketFactory.getDefault();
        SSLSocket tls = (SSLSocket) factory.createSocket(connection, host, port, true);
        SSLParameters parameters = tls.getSSLParameters();
        parameters.setEndpointIdentificationAlgorithm("HTTPS");
        tls.setSSLParameters(parameters);
        tls.setSoTimeout(IO_TIMEOUT_MILLIS);
        tls.startHandshake();
        return tls;
    }

    private void authenticate(SmtpSession session, Reply capabilities) throws IOException {
        if (username.isBlank()) {
            return;
        }
        try {
            if (capabilities.supportsAuth("PLAIN")) {
                session.command("AUTH PLAIN " + encode("\0" + username + "\0" + password), 235);
            } else if (capabilities.supportsAuth("LOGIN")) {
                session.command("AUTH LOGIN", 334);
                session.command(encode(username), 334);
                session.command(encode(password), 235);
            } else {
                throw new AuthenticationFailure();
            }
        } catch (IOException exception) {
            throw new AuthenticationFailure();
        }
    }

    private String message(String recipient, String code) {
        String body = "您的速吉学习注册验证码为 " + code + "，10 分钟内有效。";
        return "From: <" + from + ">\r\n"
                + "To: <" + recipient + ">\r\n"
                + "Date: " + DateTimeFormatter.RFC_1123_DATE_TIME.format(ZonedDateTime.now(ZoneOffset.UTC)) + "\r\n"
                + "Subject: =?UTF-8?B?" + encode("速吉学习注册验证码") + "?=\r\n"
                + "MIME-Version: 1.0\r\n"
                + "Content-Type: text/plain; charset=UTF-8\r\n"
                + "Content-Transfer-Encoding: base64\r\n\r\n"
                + MIME_BASE64.encodeToString(body.getBytes(StandardCharsets.UTF_8));
    }

    private static String encode(String value) {
        return BASE64.encodeToString(value.getBytes(StandardCharsets.UTF_8));
    }

    private static final class SmtpSession {
        private final BufferedReader input;
        private final BufferedWriter output;

        SmtpSession(Socket socket) throws IOException {
            input = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.US_ASCII));
            output = new BufferedWriter(new OutputStreamWriter(socket.getOutputStream(), StandardCharsets.US_ASCII));
        }

        Reply command(String command, int... expected) throws IOException {
            write(command);
            return expect(expected);
        }

        Reply expect(int... expected) throws IOException {
            List<String> lines = new ArrayList<>();
            int previousCode = -1;
            for (int count = 0; count < 64; count++) {
                String line = input.readLine();
                Matcher match = REPLY_LINE.matcher(line == null ? "" : line);
                if (line == null || line.length() > 512 || !match.matches()) {
                    throw new IOException("邮件服务器响应无效");
                }
                int code = Integer.parseInt(match.group(1));
                if ((previousCode != -1 && previousCode != code)
                        || Arrays.stream(expected).noneMatch(value -> value == code)) {
                    throw new IOException("邮件服务器拒绝请求");
                }
                lines.add(match.group(3) == null ? "" : match.group(3));
                if (!"-".equals(match.group(2))) {
                    return new Reply(lines);
                }
                previousCode = code;
            }
            throw new IOException("邮件服务器响应无效");
        }

        void quit() {
            try {
                write("QUIT");
            } catch (IOException ignored) {
                // 邮件服务器已确认接收邮件。
            }
        }

        private void write(String line) throws IOException {
            output.write(line);
            output.write("\r\n");
            output.flush();
        }
    }

    private record Reply(List<String> lines) {
        boolean supportsAuth(String mechanism) {
            return lines.stream()
                    .map(line -> line.toUpperCase(Locale.ROOT))
                    .filter(line -> line.startsWith("AUTH ") || line.startsWith("AUTH="))
                    .flatMap(line -> Arrays.stream(line.substring(5).strip().split("\\s+")))
                    .anyMatch(mechanism::equals);
        }
    }

    private static final class AuthenticationFailure extends IOException {
    }
}
