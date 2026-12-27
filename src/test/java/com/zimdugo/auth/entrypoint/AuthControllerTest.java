package com.zimdugo.auth.entrypoint;

import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.mock;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.cookie;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.zimdugo.auth.application.AccountWithdrawalService;
import com.zimdugo.auth.application.AuthCommandService;
import com.zimdugo.auth.application.AuthRefreshResult;
import com.zimdugo.auth.config.AuthProperties;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

class AuthControllerTest {

    private final AuthCommandService authCommandService = mock(AuthCommandService.class);
    private final MockMvc mockMvc = MockMvcBuilders.standaloneSetup(new AuthController(
        authCommandService,
        mock(AccountWithdrawalService.class),
        new RefreshTokenCookieFactory(new AuthProperties())
    )).build();

    @Test
    @DisplayName("refresh token이 교체되면 새 쿠키를 내려준다")
    void refresh_setsCookieWhenRotated() throws Exception {
        given(authCommandService.refresh("old")).willReturn(new AuthRefreshResult(1L, "a@b.c", "access", "new"));

        mockMvc.perform(post("/api/auth/refresh").cookie(new Cookie("refreshToken", "old")))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.data.accessToken").value("access"))
            .andExpect(cookie().value("refreshToken", "new"));
    }

    @Test
    @DisplayName("refresh token이 그대로면 쿠키를 다시 내려주지 않는다")
    void refresh_keepsCookieWhenNotRotated() throws Exception {
        given(authCommandService.refresh("same")).willReturn(new AuthRefreshResult(1L, "a@b.c", "access", "same"));

        mockMvc.perform(post("/api/auth/refresh").cookie(new Cookie("refreshToken", "same")))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.data.accessToken").value("access"))
            .andExpect(cookie().doesNotExist("refreshToken"));
    }
}
