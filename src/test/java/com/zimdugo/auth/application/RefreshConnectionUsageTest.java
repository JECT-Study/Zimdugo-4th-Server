package com.zimdugo.auth.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.BDDMockito.given;

import com.zaxxer.hikari.HikariDataSource;
import com.zimdugo.auth.domain.RefreshTokenRepository;
import com.zimdugo.auth.domain.RefreshTokenRotation;
import com.zimdugo.user.application.UserQueryService;
import com.zimdugo.user.domain.UserRole;
import com.zimdugo.user.domain.UserStatus;
import com.zimdugo.user.infrastructure.adapter.SocialAccountReaderAdapter;
import com.zimdugo.user.infrastructure.adapter.UserReaderAdapter;
import com.zimdugo.user.infrastructure.persistence.UserEntity;
import com.zimdugo.user.infrastructure.persistence.UserRepository;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import javax.sql.DataSource;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** Redis가 느려도 재발급이 DB 커넥션을 쥔 채 기다리지 않는지 확인한다. */
@DataJpaTest(properties = "spring.datasource.url=jdbc:h2:mem:refresh-connection-usage;DB_CLOSE_DELAY=-1")
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Transactional(propagation = Propagation.NOT_SUPPORTED)
@EnableConfigurationProperties(JwtProperties.class)
@Import({
    AuthCommandService.class,
    JwtTokenProvider.class,
    UserQueryService.class,
    UserReaderAdapter.class,
    SocialAccountReaderAdapter.class
})
class RefreshConnectionUsageTest {

    @Autowired
    private AuthCommandService authCommandService;
    @Autowired
    private JwtTokenProvider jwtTokenProvider;
    @Autowired
    private UserRepository userRepository;
    @Autowired
    private DataSource dataSource;

    @MockitoBean
    private RefreshTokenRepository refreshTokenRepository;

    @Test
    @DisplayName("재발급은 트랜잭션과 커넥션 없이 Redis의 토큰을 교체한다")
    void rotatesTokenWithoutTransactionOrConnection() throws SQLException {
        HikariDataSource pool = dataSource.unwrap(HikariDataSource.class);
        Long userId = userRepository.save(
            new UserEntity(null, "test@zimdugo.com", null, UserStatus.ACTIVE, UserRole.USER, null, null)
        ).getId();
        List<String> usages = new ArrayList<>();
        given(refreshTokenRepository.rotate(anyLong(), anyString(), anyString(), any(), any())).willAnswer(call -> {
            usages.add("transaction=" + TransactionSynchronizationManager.isActualTransactionActive()
                + ", connections=" + pool.getHikariPoolMXBean().getActiveConnections());
            return new RefreshTokenRotation(RefreshTokenRotation.Status.ROTATED, null, null);
        });

        AuthRefreshResult result = authCommandService.refresh(
            jwtTokenProvider.generateRefreshToken(userId, "sid").value());

        assertThat(result.userId()).isEqualTo(userId);
        assertThat(usages).containsExactly("transaction=false, connections=0");
    }
}
