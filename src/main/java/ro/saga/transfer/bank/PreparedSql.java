package ro.saga.transfer.bank;

import org.springframework.jdbc.core.simple.JdbcClient;

import java.time.Duration;
import java.util.List;
import java.util.regex.Pattern;

/** SQL for PostgreSQL prepared transactions. These commands cannot run inside a transaction block. */
final class PreparedSql {

    // The gid is written into the statement, so only safe characters are allowed (PostgreSQL limit: 200).
    private static final Pattern GID = Pattern.compile("[A-Za-z0-9._:-]{1,200}");

    private PreparedSql() {
    }

    static String requireValidGid(String gid) {
        if (gid == null || !GID.matcher(gid).matches()) {
            throw new IllegalArgumentException("Invalid prepared transaction id: " + gid);
        }
        return gid;
    }

    static void prepare(JdbcClient jdbc, String gid) {
        jdbc.sql("PREPARE TRANSACTION '" + requireValidGid(gid) + "'").update();
    }

    static void commitPrepared(JdbcClient jdbc, String gid) {
        jdbc.sql("COMMIT PREPARED '" + requireValidGid(gid) + "'").update();
    }

    static void rollbackPrepared(JdbcClient jdbc, String gid) {
        jdbc.sql("ROLLBACK PREPARED '" + requireValidGid(gid) + "'").update();
    }

    static List<String> listPrepared(JdbcClient jdbc, String gidPrefix) {
        return listPreparedOlderThan(jdbc, gidPrefix, Duration.ZERO);
    }

    static List<String> listPreparedOlderThan(JdbcClient jdbc, String gidPrefix, Duration age) {
        return jdbc.sql("SELECT gid FROM pg_prepared_xacts WHERE database = current_database() "
                        + "AND starts_with(gid, :prefix) AND prepared <= now() - :ms * interval '1 millisecond' "
                        + "ORDER BY prepared")
                .param("prefix", gidPrefix)
                .param("ms", age.toMillis())
                .query(String.class)
                .list();
    }

    static long countPrepared(JdbcClient jdbc) {
        return jdbc.sql("SELECT count(*) FROM pg_prepared_xacts WHERE database = current_database()")
                .query(Long.class)
                .single();
    }
}
