package com.sujistudy.auth;

import com.sujistudy.auth.RegistrationService.RegistrationException;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

class EmailVerificationInMemoryTest {

    @Test
    void verifiesCodeOnceAndLimitsFailuresWithoutRedis() {
        SmtpEmailCodeSender sender = mock(SmtpEmailCodeSender.class);
        EmailVerificationService service = new EmailVerificationService(null, sender, "fixture-signing-key");
        String email = "student@jlu.edu.cn";

        service.send(email, "203.0.113.14");
        ArgumentCaptor<String> code = ArgumentCaptor.forClass(String.class);
        verify(sender).send(eq(email), code.capture());
        assertThat(code.getValue()).matches("[0-9]{6}");

        service.verify(email, code.getValue());
        assertThatThrownBy(() -> service.verify(email, code.getValue()))
                .isInstanceOf(RegistrationException.class)
                .hasMessageContaining("失效");

        service.send("other@jlu.edu.cn", "203.0.113.15");
        for (int attempt = 1; attempt <= 5; attempt++) {
            RegistrationException exception = org.junit.jupiter.api.Assertions.assertThrows(
                    RegistrationException.class, () -> service.verify("other@jlu.edu.cn", "000000"));
            if (attempt < 5) {
                assertThat(exception.getMessage()).isEqualTo("邮箱验证码错误");
            } else {
                assertThat(exception.getMessage()).contains("错误次数过多");
            }
        }
    }
}
