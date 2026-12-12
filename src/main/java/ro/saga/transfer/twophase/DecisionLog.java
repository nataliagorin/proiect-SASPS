package ro.saga.transfer.twophase;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import ro.saga.transfer.config.AlphaBankDataSourceConfig;

import javax.sql.DataSource;

/**
 * The coordinator's log in Alpha Bank. The first decision written for a key wins, so the coordinator and recovery
 * can never decide differently for the same transfer.
 */
@Component
public class DecisionLog {

    public enum Decision {
        COMMIT,
        ABORT
    }

    private final JdbcClient jdbc;

    public DecisionLog(@Qualifier(AlphaBankDataSourceConfig.DATA_SOURCE) DataSource alphaDataSource) {
        this.jdbc = JdbcClient.create(alphaDataSource);
    }

    /** Writes {@code proposed} unless a decision exists, and returns the decision that stands. */
    public Decision decide(String idempotencyKey, Decision proposed) {
        jdbc.sql("INSERT INTO twophase_decision (idempotency_key, decision) VALUES (:key, :decision) "
                        + "ON CONFLICT (idempotency_key) DO NOTHING")
                .param("key", idempotencyKey)
                .param("decision", proposed.name())
                .update();
        return Decision.valueOf(jdbc.sql("SELECT decision FROM twophase_decision WHERE idempotency_key = :key")
                .param("key", idempotencyKey)
                .query(String.class)
                .single());
    }
}
