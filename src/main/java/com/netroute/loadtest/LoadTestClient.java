package com.netroute.loadtest;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;

/**
 * Java TCP load-testing client for NetRoute. No external tools required.
 *
 * <pre>
 * mvn -q exec:java -Dexec.mainClass=com.netroute.loadtest.LoadTestClient \
 *     -Dexec.args="--clients 20 --connections 200 --messages 5"
 * </pre>
 *
 * <p>Each connection sends the configured number of requests. The first request is
 * always {@code INFO}, which identifies the selected backend; the remaining requests
 * use the configured command. All latency figures are measured by this client around
 * real socket writes/reads.</p>
 */
public final class LoadTestClient {

    private LoadTestClient() {
    }

    public static void main(String[] args) throws InterruptedException {
        Config config;
        try {
            config = Config.parse(args);
        } catch (IllegalArgumentException e) {
            System.err.println("Configuration error: " + e.getMessage());
            System.err.println(Config.usage());
            System.exit(2);
            return;
        }

        System.out.println("=================================================");
        System.out.println(" NetRoute Load Test");
        System.out.println("=================================================");
        System.out.println("Target:            " + config.host + ":" + config.port);
        System.out.println("Clients:           " + config.clients);
        System.out.println("Connections:       " + (config.connections == 0 ? "unlimited (duration mode)" : config.connections));
        System.out.println("Requests/conn:     " + config.messages
                + (config.messages > 1
                    ? " (INFO + " + (config.messages - 1) + " x " + config.command + ")"
                    : " (INFO only)"));
        System.out.println("Inter-msg delay:   " + config.delayMs + " ms");
        System.out.println("Duration limit:    " + (config.durationSeconds == 0 ? "none" : config.durationSeconds + " s"));
        System.out.println("Command:           " + config.command);
        System.out.println("-------------------------------------------------");

        Stats stats = new Stats();
        AtomicInteger nextConnection = new AtomicInteger();
        long deadlineNanos = config.durationSeconds > 0
                ? System.nanoTime() + TimeUnit.SECONDS.toNanos(config.durationSeconds)
                : Long.MAX_VALUE;
        long startedNanos = System.nanoTime();

        ExecutorService pool = Executors.newFixedThreadPool(config.clients);
        CountDownLatch finished = new CountDownLatch(config.clients);
        for (int i = 0; i < config.clients; i++) {
            pool.execute(() -> {
                try {
                    while (true) {
                        int index = nextConnection.incrementAndGet();
                        if (config.connections > 0 && index > config.connections) {
                            break;
                        }
                        if (System.nanoTime() >= deadlineNanos) {
                            break;
                        }
                        runOneConnection(config, stats);
                    }
                } finally {
                    finished.countDown();
                }
            });
        }

        long waitSeconds = config.durationSeconds > 0
                ? config.durationSeconds + config.timeoutMs / 1000 + 30
                : Math.max(60, config.connections * config.timeoutMs / 1000 / config.clients + 60);
        finished.await(waitSeconds, TimeUnit.SECONDS);
        pool.shutdownNow();
        pool.awaitTermination(5, TimeUnit.SECONDS);
        long elapsedNanos = System.nanoTime() - startedNanos;

        printReport(config, stats, elapsedNanos);
        if (stats.success.sum() == 0 && stats.failure.sum() > 0) {
            System.exit(1);
        }
    }

    private static void runOneConnection(Config config, Stats stats) {
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress(config.host, config.port), config.timeoutMs);
            socket.setSoTimeout(config.timeoutMs);
            socket.setTcpNoDelay(true);

            BufferedWriter writer = new BufferedWriter(
                    new OutputStreamWriter(socket.getOutputStream(), StandardCharsets.UTF_8));
            BufferedReader reader = new BufferedReader(
                    new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));

            // Identify which backend served this connection.
            long requestStart = System.nanoTime();
            send(writer, "INFO");
            String info = reader.readLine();
            if (info == null) {
                throw new IOException("connection closed before INFO response");
            }
            stats.recordLatency(System.nanoTime() - requestStart);
            stats.requests.increment();
            stats.responses.increment();
            String backend = parseBackend(info);
            stats.distribution.computeIfAbsent(backend, key -> new LongAdder()).increment();

            for (int message = 1; message < config.messages; message++) {
                if (config.delayMs > 0) {
                    Thread.sleep(config.delayMs);
                }
                requestStart = System.nanoTime();
                send(writer, config.command);
                String response = reader.readLine();
                if (response == null) {
                    throw new IOException("connection closed before response " + (message + 1));
                }
                stats.requests.increment();
                stats.responses.increment();
                stats.recordLatency(System.nanoTime() - requestStart);
            }
            stats.success.increment();
        } catch (InterruptedException e) {
            // Interruption means the harness itself is shutting down (duration mode),
            // not that the proxy failed the connection, so do not count it as a failure.
            Thread.currentThread().interrupt();
        } catch (IOException e) {
            stats.failure.increment();
            if (stats.failureSamples.size() < 5) {
                stats.failureSamples.add(e.getClass().getSimpleName() + ": " + e.getMessage());
            }
        }
    }

    private static void send(BufferedWriter writer, String line) throws IOException {
        writer.write(line);
        writer.write('\n');
        writer.flush();
    }

    /** Extracts name=Backend-X from an INFO response, or PONG Backend-X from a PING response. */
    private static String parseBackend(String response) {
        for (String token : response.split("\\s+")) {
            if (token.startsWith("name=")) {
                return token.substring("name=".length());
            }
        }
        if (response.startsWith("PONG ")) {
            return response.substring(5).trim();
        }
        return "unknown";
    }

    private static void printReport(Config config, Stats stats, long elapsedNanos) {
        double elapsedSeconds = elapsedNanos / 1_000_000_000.0;
        long successes = stats.success.sum();
        long failures = stats.failure.sum();
        long totalConnections = successes + failures;
        long requests = stats.requests.sum();
        long responses = stats.responses.sum();
        double throughput = elapsedSeconds <= 0 ? 0 : totalConnections / elapsedSeconds;

        System.out.println();
        System.out.println("================ RESULTS ================");
        System.out.printf(Locale.ROOT, "Elapsed time:            %.2f s%n", elapsedSeconds);
        System.out.println("Connections attempted:   " + totalConnections);
        System.out.println("Successful connections:  " + successes);
        System.out.println("Failed connections:      " + failures);
        System.out.println("Requests sent:           " + requests);
        System.out.println("Responses received:      " + responses);
        System.out.printf(Locale.ROOT, "Connection throughput:   %.1f connections/s%n", throughput);
        System.out.println();
        System.out.println("Backend distribution (successful connections):");
        List<Map.Entry<String, LongAdder>> entries = new ArrayList<>(stats.distribution.entrySet());
        entries.sort(Map.Entry.<String, LongAdder>comparingByValue(
                Comparator.comparingLong(LongAdder::sum)).reversed());
        for (Map.Entry<String, LongAdder> entry : entries) {
            long count = entry.getValue().sum();
            double percent = successes == 0 ? 0 : count * 100.0 / successes;
            System.out.printf(Locale.ROOT, "  %-20s %6d  (%5.1f%%)%n", entry.getKey(), count, percent);
        }
        if (entries.isEmpty()) {
            System.out.println("  (no successful connections)");
        }
        System.out.println();
        System.out.println("Request/response latency (measured by the load client):");
        if (stats.latencyCount.get() == 0) {
            System.out.println("  no samples");
        } else {
            long count = stats.latencyCount.get();
            double averageMs = (stats.latencySumMicros.sum() / (double) count) / 1000.0;
            System.out.printf(Locale.ROOT, "  samples: %d, average: %.2f ms, min: %.2f ms, max: %.2f ms%n",
                    count, averageMs,
                    stats.minLatencyMicros.get() / 1000.0,
                    stats.maxLatencyMicros.get() / 1000.0);
        }
        if (failures > 0) {
            System.out.println();
            System.out.println("First failure samples:");
            for (String sample : stats.failureSamples) {
                System.out.println("  - " + sample);
            }
        }
        System.out.println("=========================================");
        System.out.println("Note: results depend on this machine, JVM warm-up and running backends.");
    }

    private static final class Stats {
        private final LongAdder success = new LongAdder();
        private final LongAdder failure = new LongAdder();
        private final LongAdder requests = new LongAdder();
        private final LongAdder responses = new LongAdder();
        private final LongAdder latencySumMicros = new LongAdder();
        private final AtomicLong latencyCount = new AtomicLong();
        private final AtomicLong minLatencyMicros = new AtomicLong(Long.MAX_VALUE);
        private final AtomicLong maxLatencyMicros = new AtomicLong();
        private final ConcurrentHashMap<String, LongAdder> distribution = new ConcurrentHashMap<>();
        private final ConcurrentLinkedQueue<String> failureSamples = new ConcurrentLinkedQueue<>();

        private void recordLatency(long nanos) {
            long micros = Math.max(0, nanos / 1000);
            latencySumMicros.add(micros);
            latencyCount.incrementAndGet();
            minLatencyMicros.accumulateAndGet(micros, Math::min);
            maxLatencyMicros.accumulateAndGet(micros, Math::max);
        }
    }

    private static final class Config {
        private String host = "localhost";
        private int port = 7000;
        private int clients = 10;
        private int connections = 100;
        private int messages = 1;
        private long delayMs = 0;
        private long durationSeconds = 0;
        private int timeoutMs = 5000;
        private String command = "PING";

        static Config parse(String[] args) {
            Config config = new Config();
            for (int i = 0; i < args.length; i++) {
                String arg = args[i];
                switch (arg) {
                    case "--host" -> config.host = requireValue(args, ++i, arg);
                    case "--port" -> config.port = parseInt(requireValue(args, ++i, arg), 1, 65535, arg);
                    case "--clients" -> config.clients = parseInt(requireValue(args, ++i, arg), 1, 1000, arg);
                    case "--connections" -> config.connections = parseInt(requireValue(args, ++i, arg), 0, 1_000_000, arg);
                    case "--messages" -> config.messages = parseInt(requireValue(args, ++i, arg), 1, 1000, arg);
                    case "--delay" -> config.delayMs = parseLong(requireValue(args, ++i, arg), 0, 60000, arg);
                    case "--duration" -> config.durationSeconds = parseLong(requireValue(args, ++i, arg), 0, 86400, arg);
                    case "--timeout" -> config.timeoutMs = parseInt(requireValue(args, ++i, arg), 100, 300000, arg);
                    case "--command" -> config.command = requireValue(args, ++i, arg).replace("\n", "").replace("\r", "");
                    case "--help", "-h" -> {
                        System.out.println(usage());
                        System.exit(0);
                    }
                    default -> throw new IllegalArgumentException("unknown option: " + arg);
                }
            }
            if (config.connections == 0 && config.durationSeconds == 0) {
                throw new IllegalArgumentException("set --connections > 0 and/or --duration > 0");
            }
            if (config.command.isBlank()) {
                throw new IllegalArgumentException("--command must not be blank");
            }
            return config;
        }

        static String usage() {
            return """
                    Usage: LoadTestClient [options]
                      --host <host>         target host (default localhost)
                      --port <port>         target TCP port (default 7000)
                      --clients <n>         parallel client threads (default 10)
                      --connections <n>     total connections; 0 = unlimited in duration mode (default 100)
                      --messages <n>        total requests per connection; the first is INFO
                                            and the rest use --command (default 1)
                      --delay <ms>          delay between messages (default 0)
                      --duration <seconds>  stop after this many seconds (default 0 = no limit)
                      --timeout <ms>        connect/read timeout (default 5000)
                      --command <text>      command sent after INFO (default PING)
                    """;
        }

        private static String requireValue(String[] args, int index, String option) {
            if (index >= args.length) {
                throw new IllegalArgumentException(option + " requires a value");
            }
            return args[index];
        }

        private static int parseInt(String value, int min, int max, String option) {
            try {
                int parsed = Integer.parseInt(value);
                if (parsed < min || parsed > max) {
                    throw new IllegalArgumentException(option + " must be between " + min + " and " + max);
                }
                return parsed;
            } catch (NumberFormatException e) {
                throw new IllegalArgumentException(option + " requires an integer");
            }
        }

        private static long parseLong(String value, long min, long max, String option) {
            try {
                long parsed = Long.parseLong(value);
                if (parsed < min || parsed > max) {
                    throw new IllegalArgumentException(option + " must be between " + min + " and " + max);
                }
                return parsed;
            } catch (NumberFormatException e) {
                throw new IllegalArgumentException(option + " requires an integer");
            }
        }
    }
}
