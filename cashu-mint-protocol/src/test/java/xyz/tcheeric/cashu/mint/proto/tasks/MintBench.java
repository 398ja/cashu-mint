package xyz.tcheeric.cashu.mint.proto.tasks;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.sun.net.httpserver.HttpServer;
import java.math.BigInteger;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicLong;
import xyz.tcheeric.cashu.common.BlindSignature;
import xyz.tcheeric.cashu.common.BlindedMessage;
import xyz.tcheeric.cashu.common.KeysetId;
import xyz.tcheeric.cashu.common.Mint;
import xyz.tcheeric.cashu.common.PrivateKey;
import xyz.tcheeric.cashu.common.PublicKey;
import xyz.tcheeric.cashu.mint.proto.domain.SignatureSource;
import xyz.tcheeric.cashu.mint.proto.service.SignatureVaultService;
import xyz.tcheeric.cashu.mint.proto.service.impl.DefaultMintProtocolService;
import xyz.tcheeric.cashu.mint.proto.service.impl.DefaultSignatureVaultService;
import xyz.tcheeric.cashu.vault.api.VaultClientFactory;
import xyz.tcheeric.cashu.vault.db.model.KeyEntity;
import xyz.tcheeric.cashu.vault.db.model.KeySetEntity;

/**
 * AAE benchmark harness for aae/dec03 (read-only during the session).
 *
 * <p>Measures issuance signing ({@link OutputSigner#signAll}) under a burst of concurrent coupon
 * finalisations, through the REAL key path: {@code MintProtocolUtil.getPrivateKeyForSigning} and the
 * real cashu-vault REST client, talking to an in-process stub of vault-jpa over real HTTP. BDHKE and
 * DLEQ are real.
 *
 * <p>The stub models the staging vault path (vault-jpa {@code GET /vault/key/keyset/{id}} plus the
 * HashiCorp read that HCKeyVault does for the chosen key) as one call of {@link #KEY_FETCH_MS}, served
 * by {@link #VAULT_CAPACITY} workers. Calibrated so the baseline saturates near the ~8 mints/s
 * (~48 key fetches/s at 6 outputs) measured on staging on 2026-11-30 (run I). The signature store
 * models the durable insert ({@code JpaSignatureVaultService}, REQUIRES_NEW) as {@link #STORE_MS}
 * behind {@link #DB_CAPACITY} connections.
 *
 * <p>Prints {@code burst_<n>_p95_ms}, {@code burst_<n>_p50_ms}, {@code burst_<n>_key_fetches},
 * {@code p95_ms_geomean} (primary metric, lower is better) and {@code peak_heap_mb}.
 * Exits non-zero if an assertion fails.
 */
public final class MintBench {

    static final int KEY_FETCH_MS = 80;
    static final int VAULT_CAPACITY = 4;
    static final int STORE_MS = 3;
    static final int DB_CAPACITY = 10;
    static final int KEYSET_SIZE = 32;
    /** A coupon's outputs: distinct powers of two, as the wallet splits a face value. */
    static final int[] COUPON = {1024, 256, 128, 64, 16, 8};
    static final int[] BURSTS = {25, 50, 100};
    static final int ROUNDS = 3;
    static final String KEYSET_ID = "00aabbccddeeff11";

    static final AtomicLong KEY_FETCHES = new AtomicLong();

    public static void main(String[] args) {
        try {
            run();
        } catch (Throwable t) {
            t.printStackTrace();
            System.out.println("ASSERTION FAILED: crashed: " + t);
            System.out.flush();
            Runtime.getRuntime().halt(4);
        }
    }

    private static void run() throws Exception {
        ch.qos.logback.classic.LoggerContext logs =
                (ch.qos.logback.classic.LoggerContext) org.slf4j.LoggerFactory.getILoggerFactory();
        logs.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME).setLevel(ch.qos.logback.classic.Level.WARN);
        logs.getLogger("xyz.tcheeric").setLevel(ch.qos.logback.classic.Level.WARN);
        logs.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME).detachAndStopAllAppenders();

        // The keyset: KEYSET_SIZE denominations, real keys.
        UUID keySetUuid = UUID.randomUUID();
        Map<Long, PrivateKey> keyByAmount = new ConcurrentHashMap<>();
        Set<KeyEntity> keys = new LinkedHashSet<>();
        KeySetEntity keySet = new KeySetEntity();
        keySet.setId(keySetUuid);
        keySet.setKeySetId(KEYSET_ID);
        keySet.setUnit("sat");
        for (int i = 0; i < KEYSET_SIZE; i++) {
            long amount = 1L << i;
            PrivateKey pk = PrivateKey.fromBytes(xyz.tcheeric.cashu.crypto.Schnorr.generatePrivateKey());
            keyByAmount.put(amount, pk);
            KeyEntity k = new KeyEntity();
            k.setAmount(BigInteger.valueOf(amount));
            k.setPrivateKey(java.util.HexFormat.of().formatHex(pk.getBytes()));
            k.setPublicKey(PrivateKey.derivePublicKey(pk).toString());
            keys.add(k);
        }

        ObjectMapper json = new ObjectMapper().registerModule(new JavaTimeModule())
                .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
        byte[] keySetBody = json.writeValueAsBytes(keySet);
        byte[] keysBody = json.writeValueAsBytes(keys);

        Semaphore vault = new Semaphore(VAULT_CAPACITY, true);
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 512);
        server.setExecutor(Executors.newFixedThreadPool(256));
        server.createContext("/vault/keyset/id/", ex -> {
            reply(ex, keySetBody);
        });
        server.createContext("/vault/key/keyset/", ex -> {
            KEY_FETCHES.incrementAndGet();
            vault.acquireUninterruptibly();
            try {
                sleep(KEY_FETCH_MS);
            } finally {
                vault.release();
            }
            reply(ex, keysBody);
        });
        server.start();
        System.setProperty("vault.base.url", "http://127.0.0.1:" + server.getAddress().getPort());
        System.setProperty("vault.api.token", "aae-bench");
        VaultClientFactory.setBackend(VaultClientFactory.Backend.DB);

        DefaultMintProtocolService service = new DefaultMintProtocolService();
        Semaphore db = new Semaphore(DB_CAPACITY, true);
        SignatureVaultService inner = new DefaultSignatureVaultService();
        SignatureVaultService store = new SignatureVaultService() {
            @Override
            public void store(BlindedMessage m, BlindSignature s, SignatureSource src)
                    throws xyz.tcheeric.cashu.common.util.CashuErrorException {
                db.acquireUninterruptibly();
                try {
                    sleep(STORE_MS);
                    inner.store(m, s, src);
                } finally {
                    db.release();
                }
            }

            @Override
            public BlindSignature retrieve(BlindedMessage m)
                    throws xyz.tcheeric.cashu.common.util.CashuErrorException {
                return inner.retrieve(m);
            }

            @Override
            public boolean isDurable() {
                return true;
            }
        };
        Mint mint = new Mint(UUID.randomUUID().toString());

        // Warm-up: JIT, HTTP connections, keyset cache.
        burst(20, mint, service, store, keyByAmount);

        double logSum = 0;
        for (int n : BURSTS) {
            List<Long> lat = new ArrayList<>();
            KEY_FETCHES.set(0);
            for (int r = 0; r < ROUNDS; r++) {
                lat.addAll(burst(n, mint, service, store, keyByAmount));
            }
            long[] sorted = lat.stream().mapToLong(Long::longValue).sorted().toArray();
            double p95 = sorted[(int) Math.ceil(0.95 * sorted.length) - 1] / 1e6;
            double p50 = sorted[sorted.length / 2] / 1e6;
            System.out.printf("burst_%d_p95_ms: %.1f%n", n, p95);
            System.out.printf("burst_%d_p50_ms: %.1f%n", n, p50);
            System.out.printf("burst_%d_key_fetches: %d%n", n, KEY_FETCHES.get() / ROUNDS);
            logSum += Math.log(p95);
        }
        System.out.printf("p95_ms_geomean: %.2f%n", Math.exp(logSum / BURSTS.length));
        Runtime rt = Runtime.getRuntime();
        System.out.printf("peak_heap_mb: %.1f%n", (rt.totalMemory() - rt.freeMemory()) / 1048576.0);
        server.stop(0);
        System.exit(0);
    }

    /** n concurrent finalisations released at once; returns each one's latency in ns. */
    private static List<Long> burst(int n, Mint mint, DefaultMintProtocolService service,
                                    SignatureVaultService store, Map<Long, PrivateKey> keyByAmount)
            throws Exception {
        List<List<BlindedMessage>> requests = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            List<BlindedMessage> outs = new ArrayList<>();
            for (int amount : COUPON) {
                BlindedMessage bm = new BlindedMessage();
                bm.setAmount(amount);
                bm.setKeySetId(KeysetId.fromString(KEYSET_ID));
                PrivateKey r = PrivateKey.fromBytes(xyz.tcheeric.cashu.crypto.Schnorr.generatePrivateKey());
                bm.setBlindedMessage(PublicKey.fromBytes(PrivateKey.derivePublicKey(r).getBytes()));
                outs.add(bm);
            }
            requests.add(outs);
        }
        ExecutorService pool = Executors.newFixedThreadPool(n);
        CountDownLatch go = new CountDownLatch(1);
        List<java.util.concurrent.Future<Long>> futures = new ArrayList<>();
        for (List<BlindedMessage> outs : requests) {
            futures.add(pool.submit(() -> {
                go.await();
                long t0 = System.nanoTime();
                List<BlindSignature> sigs = OutputSigner.signAll(mint, outs, service, store, SignatureSource.MINT);
                long dt = System.nanoTime() - t0;
                check(outs, sigs, keyByAmount);
                return dt;
            }));
        }
        go.countDown();
        List<Long> out = new ArrayList<>();
        for (var f : futures) {
            out.add(f.get());
        }
        pool.shutdown();
        return out;
    }

    /** Assertion 1 and 2: one signature per output, in order, made with that output's exact key. */
    private static void check(List<BlindedMessage> outs, List<BlindSignature> sigs, Map<Long, PrivateKey> keys) {
        if (sigs.size() != outs.size()) {
            fail("one signature per output: " + sigs.size() + " of " + outs.size());
        }
        for (int i = 0; i < outs.size(); i++) {
            BlindedMessage bm = outs.get(i);
            BlindSignature s = sigs.get(i);
            if (s.getAmount() != bm.getAmount()) {
                fail("order/amount mismatch at " + i);
            }
            PrivateKey k = keys.get((long) bm.getAmount());
            byte[] expected = xyz.tcheeric.cashu.crypto.BDHKEUtils.signBlindedMessage(
                    bm.getBlindedMessage().getBytes(), k.getBytes());
            if (!Arrays.equals(normalise(expected), s.getBlindedSignature().getCompressedBytes())) {
                fail("signature at " + i + " was not made with the key for amount " + bm.getAmount());
            }
        }
    }

    private static byte[] normalise(byte[] sig) {
        if (sig.length == 33) {
            return sig;
        }
        return xyz.tcheeric.cashu.common.Signature.fromBytes(sig).getCompressedBytes();
    }

    private static void fail(String what) {
        System.out.println("ASSERTION FAILED: " + what);
        System.out.flush();
        Runtime.getRuntime().halt(3);
    }

    private static void reply(com.sun.net.httpserver.HttpExchange ex, byte[] body) throws java.io.IOException {
        ex.getResponseHeaders().add("Content-Type", "application/json");
        ex.sendResponseHeaders(200, body.length);
        try (var os = ex.getResponseBody()) {
            os.write(body);
        }
    }

    private static void sleep(int ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    @SuppressWarnings("unused")
    private static String utf8(byte[] b) {
        return new String(b, StandardCharsets.UTF_8);
    }
}
