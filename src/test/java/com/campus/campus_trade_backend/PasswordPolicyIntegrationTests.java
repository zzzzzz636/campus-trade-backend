package com.campus.campus_trade_backend;

import com.campus.campus_trade_backend.auth.dto.LoginRequest;
import com.campus.campus_trade_backend.auth.dto.RegisterRequest;
import com.campus.campus_trade_backend.auth.service.AuthService;
import com.campus.campus_trade_backend.auth.service.RegistrationService;
import com.campus.campus_trade_backend.auth.verification.LocalConsoleMailSender;
import com.campus.campus_trade_backend.auth.verification.VerificationService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.ObjectMapper;

import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest(properties = "spring.datasource.url=jdbc:h2:mem:campustrade_password_policy;MODE=MySQL;DB_CLOSE_DELAY=-1;DATABASE_TO_LOWER=TRUE")
@AutoConfigureMockMvc
class PasswordPolicyIntegrationTests {
    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;
    @Autowired VerificationService verification;
    @Autowired LocalConsoleMailSender mail;
    @Autowired RegistrationService registration;
    @Autowired AuthService auth;

    @Test
    void invalidRegistrationPasswordDoesNotConsumeCodeAndAccepts72Utf8Bytes() throws Exception {
        String email = UUID.randomUUID() + "@example.invalid";
        verification.send(email);
        String code = mail.latestCodeForTest(email);
        Map<String, String> body = Map.of("email", email, "nickname", "测试",
                "code", code, "password", "密".repeat(30));
        mvc.perform(post("/api/auth/register").contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(body)))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.detail").value(
                        org.hamcrest.Matchers.containsString("72 字节")));
        assertEquals(HttpStatus.BAD_REQUEST, assertThrows(ResponseStatusException.class,
                () -> registration.register(new RegisterRequest(email, "密".repeat(30), "测试", code)))
                .getStatusCode());
        // 相同验证码仍可使用；24 个中文字符恰好是 72 个 UTF-8 字节。
        mvc.perform(post("/api/auth/register").contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(Map.of("email", email, "nickname", "测试",
                                "code", code, "password", "密".repeat(24)))))
                .andExpect(status().isCreated());
        assertNotNull(auth.login(new LoginRequest(email, "密".repeat(24))).accessToken());
    }

    @Test
    void invalidChangeAndResetPreservePasswordAndResetCode() throws Exception {
        String email = UUID.randomUUID() + "@example.invalid";
        verification.send(email);
        long user = registration.register(new RegisterRequest(email, "password123", "测试",
                mail.latestCodeForTest(email))).id();
        String token = auth.login(new LoginRequest(email, "password123")).accessToken();
        mvc.perform(post("/api/auth/me/password").header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(Map.of(
                                "currentPassword", "password123", "newPassword", "密".repeat(30)))))
                .andExpect(status().isBadRequest());
        assertEquals(HttpStatus.BAD_REQUEST, assertThrows(ResponseStatusException.class,
                () -> auth.changePassword(user, "password123", "密".repeat(30))).getStatusCode());
        assertNotNull(auth.login(new LoginRequest(email, "password123")).accessToken());

        verification.sendForPasswordReset(email);
        String code = mail.latestCodeForTest(email);
        mvc.perform(post("/api/auth/password-reset").contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(Map.of("email", email, "code", code,
                                "newPassword", "密".repeat(30)))))
                .andExpect(status().isBadRequest());
        assertEquals(HttpStatus.BAD_REQUEST, assertThrows(ResponseStatusException.class,
                () -> auth.resetPassword(email, code, "密".repeat(30))).getStatusCode());
        mvc.perform(post("/api/auth/password-reset").contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(Map.of("email", email, "code", code,
                                "newPassword", "密".repeat(24)))))
                .andExpect(status().isNoContent());
        assertNotNull(auth.login(new LoginRequest(email, "密".repeat(24))).accessToken());
        mvc.perform(get("/api/auth/me").header("Authorization", "Bearer " + token))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void loginAndCurrentPasswordHandleOver72BytesSafelyAndRejectExcessiveLength() throws Exception {
        String email = UUID.randomUUID() + "@example.invalid";
        verification.send(email);
        registration.register(new RegisterRequest(email, "password123", "测试",
                mail.latestCodeForTest(email)));
        String token = auth.login(new LoginRequest(email, "password123")).accessToken();

        mvc.perform(post("/api/auth/login").contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(Map.of("email", email, "password", "密".repeat(30)))))
                .andExpect(status().isUnauthorized());
        mvc.perform(post("/api/auth/login").contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(Map.of("email", email, "password", "a".repeat(257)))))
                .andExpect(status().isBadRequest());
        mvc.perform(post("/api/auth/me/password").header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(Map.of("currentPassword", "密".repeat(30), "newPassword", "newpass123"))))
                .andExpect(status().isBadRequest());
        mvc.perform(post("/api/auth/me/password").header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(Map.of("currentPassword", "a".repeat(257), "newPassword", "newpass123"))))
                .andExpect(status().isBadRequest());
    }
}
