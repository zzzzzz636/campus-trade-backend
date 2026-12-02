package com.campus.campus_trade_backend.auth.service;

import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import java.nio.charset.StandardCharsets;

/** 所有密码写入入口共用；必须在消耗验证码或调用 BCrypt 之前检查。 */
public final class PasswordPolicy {
    private PasswordPolicy() { }

    public static void requireValidNewPassword(String password) {
        if (password == null || password.isBlank() || password.length() < 8
                || password.getBytes(StandardCharsets.UTF_8).length > 72) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "密码至少 8 个字符，且不能超过 72 字节（中文通常每字占 3 字节）");
        }
    }
}
