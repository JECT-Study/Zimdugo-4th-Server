package com.zimdugo.auth.entrypoint.filter;

import static org.assertj.core.api.Assertions.assertThat;

import com.zimdugo.auth.application.AccessTokenValidationService;
import com.zimdugo.auth.application.JwtProperties;
import com.zimdugo.auth.application.JwtTokenProvider;
import com.zimdugo.auth.domain.AuthTokens;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;

class JwtAuthenticationFilterTest {

    private JwtAuthenticationFilter filter;
    private AuthTokens tokens;

    @BeforeEach
    void setUp() {
        JwtTokenProvider provider = new JwtTokenProvider(
            new JwtProperties("test-secret-key-must-be-32-bytes!!", 900L, 2592000L, 30L));
        provider.init();
        filter = new JwtAuthenticationFilter(provider, new AccessTokenValidationService(provider));
        tokens = provider.generateTokens(1L, "test@zimdugo.com", "USER", "sid");
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
    }

    @Test
    @DisplayName("access token을 Bearer로 보내면 인증된다")
    void accessToken_isAuthenticated() throws Exception {
        assertThat(authenticate(tokens.accessToken()).getName()).isEqualTo("1");
    }

    @Test
    @DisplayName("refresh token을 Bearer로 보내면 인증되지 않는다")
    void refreshToken_isNotAuthenticated() throws Exception {
        assertThat(authenticate(tokens.refreshToken())).isNull();
    }

    private Authentication authenticate(String token) throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.addHeader("Authorization", "Bearer " + token);
        filter.doFilter(request, new MockHttpServletResponse(), new MockFilterChain());
        return SecurityContextHolder.getContext().getAuthentication();
    }
}
