package ro.saga.transfer.bank;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import ro.saga.transfer.common.Bank;
import ro.saga.transfer.common.BankUnavailableException;
import ro.saga.transfer.config.AlphaBankDataSourceConfig;
import ro.saga.transfer.config.BetaBankDataSourceConfig;

import javax.sql.DataSource;
import java.sql.SQLException;
import java.time.Duration;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;

/** PostgreSQL prepared transactions on both banks, for the two-phase commit variant. */
@Component
public class PreparedTransactions {

    private final Map<Bank, DataSource> dataSources = new EnumMap<>(Bank.class);

    public PreparedTransactions(
            @Qualifier(AlphaBankDataSourceConfig.DATA_SOURCE) DataSource alphaDataSource,
            @Qualifier(BetaBankDataSourceConfig.DATA_SOURCE) DataSource betaDataSource) {
        dataSources.put(Bank.ALPHA, alphaDataSource);
        dataSources.put(Bank.BETA, betaDataSource);
    }

    /** Opens a local transaction on {@code bank}, to be prepared under {@code gid}. */
    public PreparedBranch begin(Bank bank, String gid) {
        try {
            return new PreparedBranch(bank, gid, dataSources.get(bank).getConnection());
        } catch (SQLException e) {
            throw new BankUnavailableException(bank.displayName() + " unavailable", e);
        }
    }

    public void commitPrepared(Bank bank, String gid) {
        PreparedSql.commitPrepared(jdbc(bank), gid);
    }

    public void rollbackPrepared(Bank bank, String gid) {
        PreparedSql.rollbackPrepared(jdbc(bank), gid);
    }

    /** Prepared transactions of {@code bank} whose gid starts with {@code gidPrefix}, oldest first. */
    public List<String> listPrepared(Bank bank, String gidPrefix) {
        return PreparedSql.listPrepared(jdbc(bank), gidPrefix);
    }

    /** For recovery: like {@link #listPrepared}, but only those prepared more than {@code age} ago. */
    public List<String> listPreparedOlderThan(Bank bank, String gidPrefix, Duration age) {
        return PreparedSql.listPreparedOlderThan(jdbc(bank), gidPrefix, age);
    }

    private JdbcClient jdbc(Bank bank) {
        return JdbcClient.create(dataSources.get(bank));
    }
}
