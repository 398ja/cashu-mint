package xyz.tcheeric.cashu.mint.proto.util;

import org.slf4j.MDC;

import java.util.concurrent.ThreadLocalRandom;

/**
 * A short per-request correlation id shared by the NUT-07 checkstate and NUT-09 restore log lines
 * (#612), so support can tie a wallet's restore and checkstate calls together.
 *
 * <p>Held in the SLF4J MDC under {@link #KEY}. It is random and carries nothing from the request.
 */
public final class RequestCorrelation {

    public static final String KEY = "cid";

    private RequestCorrelation() {
    }

    /** Starts a fresh id for this request thread and returns it. Pair with {@link #end()}. */
    public static String begin() {
        String id = fresh();
        MDC.put(KEY, id);
        return id;
    }

    /**
     * The current id, or a fresh unscoped one when no request scope was begun (a direct call), so
     * nothing is left behind in a pooled thread's MDC.
     */
    public static String current() {
        String id = MDC.get(KEY);
        return id != null ? id : fresh();
    }

    private static String fresh() {
        return String.format("%08x", ThreadLocalRandom.current().nextInt());
    }

    public static void end() {
        MDC.remove(KEY);
    }
}
