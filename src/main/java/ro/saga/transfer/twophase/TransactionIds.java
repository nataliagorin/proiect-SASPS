package ro.saga.transfer.twophase;

import ro.saga.transfer.common.Bank;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Locale;

/**
 * Prepared transaction ids: {@code v4.<key in base64url>.<bank>}. The key is encoded because it may contain any
 * character, and decoded back by recovery to find the decision.
 */
final class TransactionIds {

    static final String PREFIX = "v4.";
    private static final int MAX_LENGTH = 200;

    private TransactionIds() {
    }

    static String of(String idempotencyKey, Bank bank) {
        String encoded = Base64.getUrlEncoder().withoutPadding()
                .encodeToString(idempotencyKey.getBytes(StandardCharsets.UTF_8));
        String gid = PREFIX + encoded + "." + bank.name().toLowerCase(Locale.ROOT);
        if (gid.length() > MAX_LENGTH) {
            throw new IllegalArgumentException("Idempotency key too long for a prepared transaction id");
        }
        return gid;
    }

    static String keyOf(String gid) {
        if (!gid.startsWith(PREFIX) || gid.lastIndexOf('.') <= PREFIX.length()) {
            throw new IllegalArgumentException("Not a V4 transaction id: " + gid);
        }
        String encoded = gid.substring(PREFIX.length(), gid.lastIndexOf('.'));
        return new String(Base64.getUrlDecoder().decode(encoded), StandardCharsets.UTF_8);
    }
}
