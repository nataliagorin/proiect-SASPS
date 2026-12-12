package ro.saga.transfer.bank;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import ro.saga.transfer.common.Bank;
import ro.saga.transfer.common.TransferRequest;

import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;

/**
 * One bank's side of a two-phase commit: a local transaction kept open until {@link #prepare()}.
 * Closing it before {@code prepare()} rolls it back.
 */
public final class PreparedBranch implements AutoCloseable {

    private final Bank bank;
    private final String gid;
    private final Connection connection;
    private final JdbcClient jdbc;
    private boolean prepared;

    PreparedBranch(Bank bank, String gid, Connection connection) throws SQLException {
        this.bank = bank;
        this.gid = PreparedSql.requireValidGid(gid);
        this.connection = connection;
        connection.setAutoCommit(false);
        this.jdbc = JdbcClient.create(new SingleConnectionDataSource(connection, true));
    }

    public Bank bank() {
        return bank;
    }

    public String gid() {
        return gid;
    }

    /**
     * Fails a lock wait after {@code timeout} instead of waiting forever. Two-phase transfers in opposite
     * directions can deadlock across the two databases, which PostgreSQL cannot detect.
     */
    public void lockTimeout(Duration timeout) {
        requireOpen();
        jdbc.sql("SET LOCAL lock_timeout = '" + timeout.toMillis() + "ms'").update();
    }

    /**
     * Source bank: inserts the row as COMPLETED and debits. Returns the row id.
     *
     * @throws InsufficientFundsException the branch must then be closed, which rolls it back
     * @throws DuplicateTransferException the key already has a row here
     */
    public long debitAndRecord(TransferRequest request) {
        requireOpen();
        return TransferSql.debitAndRecordCompleted(jdbc, request);
    }

    /** Destination bank: inserts the row and credits. False if this key was already credited. */
    public boolean creditAndRecord(TransferRequest request) {
        requireOpen();
        return TransferSql.creditOnce(jdbc, request);
    }

    /** Ends the local transaction with {@code PREPARE TRANSACTION}; the changes stay locked until commit. */
    public void prepare() {
        requireOpen();
        PreparedSql.prepare(jdbc, gid);
        prepared = true;
    }

    public boolean isPrepared() {
        return prepared;
    }

    @Override
    public void close() {
        try {
            if (!prepared) {
                connection.rollback();
            }
        } catch (SQLException e) {
            throw new IllegalStateException("Could not roll back branch " + gid + " in " + bank.displayName(), e);
        } finally {
            try {
                connection.setAutoCommit(true);
                connection.close();
            } catch (SQLException ignored) {
                // The pool discards a broken connection.
            }
        }
    }

    private void requireOpen() {
        if (prepared) {
            throw new IllegalStateException("Branch " + gid + " is already prepared");
        }
    }
}
