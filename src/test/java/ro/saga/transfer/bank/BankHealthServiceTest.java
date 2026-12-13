package ro.saga.transfer.bank;

import org.junit.jupiter.api.Test;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.SQLException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class BankHealthServiceTest {

    @Test
    void upWhenBothBanksAnswer() throws SQLException {
        BankHealthService service = new BankHealthService(answering(true), answering(true));

        assertThat(service.checkBanks().status()).isEqualTo(HealthStatus.UP);
    }

    @Test
    void downWhenAPooledConnectionNoLongerAnswers() throws SQLException {
        DataSource beta = answering(false);
        BankHealthService service = new BankHealthService(answering(true), beta);

        BanksHealth health = service.checkBanks();

        assertThat(health.status()).isEqualTo(HealthStatus.DOWN);
        assertThat(health.banks().get("beta_bank").status()).isEqualTo(HealthStatus.DOWN);
        assertThat(health.banks().get("alpha_bank").status()).isEqualTo(HealthStatus.UP);
        verify(beta.getConnection()).close();
    }

    @Test
    void downWhenNoConnectionCanBeObtained() throws SQLException {
        DataSource beta = mock(DataSource.class);
        when(beta.getConnection()).thenThrow(new SQLException("Connection is not available, request timed out"));

        BanksHealth health = new BankHealthService(answering(true), beta).checkBanks();

        assertThat(health.banks().get("beta_bank").status()).isEqualTo(HealthStatus.DOWN);
    }

    private static DataSource answering(boolean valid) throws SQLException {
        Connection connection = mock(Connection.class);
        when(connection.isValid(2)).thenReturn(valid);
        DataSource dataSource = mock(DataSource.class);
        when(dataSource.getConnection()).thenReturn(connection);
        return dataSource;
    }
}
