package com.campus.campus_trade_backend;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpStatus;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(properties = "spring.datasource.url=jdbc:h2:mem:campustrade_exception_handler;MODE=MySQL;DB_CLOSE_DELAY=-1;DATABASE_TO_LOWER=TRUE")
@AutoConfigureMockMvc(addFilters = false)
@Import(GlobalExceptionHandlerTests.ProbeController.class)
class GlobalExceptionHandlerTests {
    @Autowired MockMvc mvc;
    @Value("${server.error.include-message}") String includeMessage;

    @Test
    void unexpectedExceptionLogsServerSideButHidesSensitiveDetailsFromClient() throws Exception {
        mvc.perform(get("/test/error/unexpected"))
                .andExpect(status().isInternalServerError())
                .andExpect(jsonPath("$.detail").value("服务处理失败，请稍后重试"))
                .andExpect(jsonPath("$.errorCode").value("INTERNAL_ERROR"))
                .andExpect(content().string(not(containsString("jdbc:mysql://private-db"))))
                .andExpect(content().string(not(containsString("C:\\private\\secret"))));
        assertEquals("never", includeMessage);
    }

    @Test
    void businessAndFrameworkClientErrorsRetainTheirStatus() throws Exception {
        mvc.perform(get("/test/error/conflict"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail").value("商品状态冲突"));
        mvc.perform(get("/test/error/unauthorized")).andExpect(status().isUnauthorized());
        mvc.perform(get("/test/error/forbidden")).andExpect(status().isForbidden());
        mvc.perform(get("/test/error/does-not-exist")).andExpect(status().isNotFound());
        mvc.perform(post("/test/error/conflict")).andExpect(status().isMethodNotAllowed());
    }

    @Test
    void beanValidationKeepsReadableClientMessage() throws Exception {
        mvc.perform(post("/test/error/validate").contentType("application/json")
                        .content("{\"title\":\"\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.detail").value(containsString("title")));
    }

    @RestController
    static class ProbeController {
        @GetMapping("/test/error/unexpected")
        void unexpected() { throw new RuntimeException("jdbc:mysql://private-db C:\\private\\secret"); }

        @GetMapping("/test/error/conflict")
        void conflict() { throw new ResponseStatusException(HttpStatus.CONFLICT, "商品状态冲突"); }

        @GetMapping("/test/error/unauthorized")
        void unauthorized() { throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "请登录"); }

        @GetMapping("/test/error/forbidden")
        void forbidden() { throw new ResponseStatusException(HttpStatus.FORBIDDEN, "无权访问"); }

        @PostMapping("/test/error/validate")
        void validate(@Valid @RequestBody Probe body) { }
    }

    record Probe(@NotBlank String title) { }
}
