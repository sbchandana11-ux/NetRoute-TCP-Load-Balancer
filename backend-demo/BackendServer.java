import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Instant;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.LongAdder;

/**
 * NetRoute demo TCP backend (standalone, no Maven/Spring required).
 *
 * <p>Compile:  javac -d backend-demo/out backend-demo/BackendServer.java
 * <br>Run:     java -cp backend-demo/out BackendServer --name Backend-A --port 9001</p>
 *
 * <h2>Protocol</h2>
 * Newline-delimited UTF-8 text. One request line produces one response line.
 * Maximum request line length is 8192 bytes.
 *
 * <pre>
 * PING              -> PONG &lt;name&gt;
 * INFO              -> INFO name=... port=... connections=... requests=... active=... uptime=...
 * ECHO &lt;text&gt;       -> ECHO &lt;text&gt;
 * DELAY &lt;ms&gt;        -> DELAY &lt;ms&gt; name=&lt;name&gt;
 * STATUS            -> STATUS name=... state=RUNNING active=... requests=...
 * QUIT              -> BYE name=&lt;name&gt;   (server closes the connection)
 * CRASH             -> CRASHING name=...  (process exits; used to simulate failure)
 * anything else     -> ERROR unknown command
 * </pre>
 *
 * <p>Options: --name, --port, --delay &lt;ms&gt;, --fail-after &lt;requests&gt;,
 * --reject (accept and immediately close, simulating a broken application),
 * --verbose (log every request).</p>
 */
public final class BackendServer {

    private static final int MAX_LINE_BYTES = 8192;
    private static final String LINE_TOO_LONG = "\u0000LINE_TOO_LONG";

    private static final LongAdder totalConnections = new LongAdder();
    private static final LongAdder activeConnections = new LongAdder();
    private static final LongAdder totalRequests = new LongAdder();
    private static final AtomicInteger connectionSequence = new AtomicInteger();
    private static final AtomicBoolean running = new AtomicBoolean(true);
    private static final long startedAtMillis = System.currentTimeMillis();

    private static volatile ServerSocket serverSocket;
    private static volatile String pidFile;

    private BackendServer() {
    }

    public static void main(String[] args) {
        Config config;
        try {
            config = Config.parse(args);
        } catch (IllegalArgumentException e) {
            System.err.println("Configuration error: " + e.getMessage());
            System.err.println("Usage: BackendServer --name Backend-A --port 9001 [--delay 0] "
                    + "[--fail-after N] [--reject] [--verbose]");
            System.exit(2);
            return;
        }

        try {
            ServerSocket server = new ServerSocket();
            server.setReuseAddress(true);
            server.bind(new InetSocketAddress(config.port), 100);
            serverSocket = server;
            int actualPort = server.getLocalPort();

            writePidFile(config.name);
            Runtime.getRuntime().addShutdownHook(new Thread(() -> {
                running.set(false);
                closeQuietly(server);
                deletePidFile();
                System.out.println("[" + timestamp() + "] " + config.name + " stopped");
            }));

            System.out.println("========================================");
            System.out.println(" NetRoute Demo Backend");
            System.out.println(" Name:      " + config.name);
            System.out.println(" Listening: 0.0.0.0:" + actualPort);
            System.out.println(" Delay:     " + config.delayMs + " ms per response");
            System.out.println(" Protocol:  newline-delimited UTF-8 (PING, INFO, ECHO, DELAY, STATUS, QUIT, CRASH)");
            System.out.println("========================================");
            System.out.println("READY name=" + config.name + " port=" + actualPort);

            ExecutorService workers = Executors.newVirtualThreadPerTaskExecutor();
            while (running.get()) {
                Socket socket;
                try {
                    socket = server.accept();
                } catch (IOException e) {
                    if (running.get()) {
                        System.err.println("[" + timestamp() + "] accept failed: " + e.getMessage());
                    }
                    break;
                }
                totalConnections.increment();
                activeConnections.increment();
                workers.submit(() -> handle(socket, config, actualPort));
            }
            workers.shutdown();
        } catch (IOException e) {
            System.err.println("[" + timestamp() + "] Unable to start " + config.name + ": " + e.getMessage());
            System.exit(1);
        }
    }

    private static void handle(Socket socket, Config config, int port) {
        int connectionId = connectionSequence.incrementAndGet();
        try (Socket client = socket) {
            client.setTcpNoDelay(true);
            if (config.reject) {
                // Simulates a backend whose application layer is broken.
                return;
            }
            InputStream in = new BufferedInputStream(client.getInputStream());
            OutputStream out = client.getOutputStream();
            if (config.verbose) {
                System.out.println("[" + timestamp() + "] " + config.name + " connection " + connectionId
                        + " accepted from " + client.getRemoteSocketAddress());
            }

            while (running.get()) {
                String line = readLine(in);
                if (line == null) {
                    break;
                }
                if (LINE_TOO_LONG.equals(line)) {
                    writeLine(out, "ERROR request line too long");
                    break;
                }
                totalRequests.increment();

                if (config.delayMs > 0) {
                    try {
                        Thread.sleep(config.delayMs);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                }

                String response = process(line, config, port);
                if (response == null) {
                    writeLine(out, "BYE name=" + config.name);
                    break;
                }
                if (response.startsWith("__CRASH__")) {
                    writeLine(out, "CRASHING name=" + config.name);
                    System.out.println("[" + timestamp() + "] " + config.name
                            + " simulated crash requested by client");
                    running.set(false);
                    closeQuietly(serverSocket);
                    // Give the response a moment to flush before the process exits.
                    try {
                        Thread.sleep(100);
                    } catch (InterruptedException ignored) {
                        Thread.currentThread().interrupt();
                    }
                    System.exit(1);
                }
                writeLine(out, response);

                if (config.verbose) {
                    System.out.println("[" + timestamp() + "] " + config.name + " connection " + connectionId
                            + " request='" + abbreviate(line) + "'");
                }
                if (config.failAfter > 0 && totalRequests.sum() >= config.failAfter) {
                    System.out.println("[" + timestamp() + "] " + config.name + " reached --fail-after="
                            + config.failAfter + "; exiting to simulate a crash");
                    running.set(false);
                    closeQuietly(serverSocket);
                    System.exit(1);
                }
                if (totalRequests.sum() % 50 == 0) {
                    System.out.println("[" + timestamp() + "] " + config.name + " served "
                            + totalRequests.sum() + " requests across " + totalConnections.sum()
                            + " connections");
                }
            }
        } catch (IOException e) {
            if (config.verbose) {
                System.out.println("[" + timestamp() + "] " + config.name + " connection " + connectionId
                        + " ended: " + e.getMessage());
            }
        } finally {
            activeConnections.decrement();
            if (config.verbose) {
                System.out.println("[" + timestamp() + "] " + config.name + " connection " + connectionId + " closed");
            }
        }
    }

    /** Returns the response line, null to close, or a CRASH marker. */
    private static String process(String rawLine, Config config, int port) {
        String line = rawLine.strip();
        if (line.isEmpty()) {
            return "ERROR empty command";
        }
        int space = line.indexOf(' ');
        String command = (space < 0 ? line : line.substring(0, space)).toUpperCase(Locale.ROOT);
        String argument = space < 0 ? "" : line.substring(space + 1).strip();
        long uptimeSeconds = (System.currentTimeMillis() - startedAtMillis) / 1000;

        return switch (command) {
            case "PING" -> "PONG " + config.name;
            case "INFO" -> "INFO name=" + config.name
                    + " port=" + port
                    + " connections=" + totalConnections.sum()
                    + " requests=" + totalRequests.sum()
                    + " active=" + activeConnections.sum()
                    + " uptime=" + uptimeSeconds
                    + " timestamp=" + Instant.now();
            case "ECHO" -> "ECHO " + abbreviate(argument);
            case "DELAY" -> handleDelay(argument, config);
            case "STATUS" -> "STATUS name=" + config.name
                    + " state=RUNNING"
                    + " active=" + activeConnections.sum()
                    + " requests=" + totalRequests.sum();
            case "QUIT" -> null;
            case "CRASH" -> "__CRASH__";
            default -> "ERROR unknown command: " + abbreviate(command);
        };
    }

    private static String handleDelay(String argument, Config config) {
        long delay;
        try {
            delay = Long.parseLong(argument);
        } catch (NumberFormatException e) {
            return "ERROR DELAY requires a number of milliseconds";
        }
        if (delay < 0 || delay > 30000) {
            return "ERROR DELAY must be between 0 and 30000 ms";
        }
        try {
            Thread.sleep(delay);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return "ERROR interrupted";
        }
        return "DELAY " + delay + " name=" + config.name;
    }

    /** Reads one newline-terminated line with a hard byte limit. */
    private static String readLine(InputStream in) throws IOException {
        ByteArrayOutputStream buffer = new ByteArrayOutputStream(128);
        int value;
        while ((value = in.read()) != -1) {
            if (value == '\n') {
                byte[] bytes = buffer.toByteArray();
                int length = bytes.length;
                if (length > 0 && bytes[length - 1] == '\r') {
                    length--;
                }
                return new String(bytes, 0, length, StandardCharsets.UTF_8);
            }
            if (buffer.size() >= MAX_LINE_BYTES) {
                // Drain the rest of the oversized line so the client gets a clear error.
                while ((value = in.read()) != -1 && value != '\n') {
                    // discard
                }
                return LINE_TOO_LONG;
            }
            buffer.write(value);
        }
        return buffer.size() == 0 ? null : buffer.toString(StandardCharsets.UTF_8);
    }

    private static void writeLine(OutputStream out, String line) throws IOException {
        out.write(line.getBytes(StandardCharsets.UTF_8));
        out.write('\n');
        out.flush();
    }

    private static void writePidFile(String name) {
        try {
            Path directory = Paths.get("backend-demo", "run");
            Files.createDirectories(directory);
            Path file = directory.resolve(name.replaceAll("[^A-Za-z0-9_-]", "_") + ".pid");
            Files.writeString(file, Long.toString(ProcessHandle.current().pid()));
            pidFile = file.toString();
        } catch (IOException e) {
            System.err.println("Warning: could not write PID file: " + e.getMessage());
        }
    }

    private static void deletePidFile() {
        if (pidFile == null) {
            return;
        }
        try {
            Files.deleteIfExists(Paths.get(pidFile));
        } catch (IOException ignored) {
            // Best effort.
        }
    }

    private static String abbreviate(String value) {
        String singleLine = value.replace('\r', ' ').replace('\n', ' ');
        return singleLine.length() <= 120 ? singleLine : singleLine.substring(0, 117) + "...";
    }

    private static String timestamp() {
        return java.time.LocalTime.now().withNano(0).toString();
    }

    private static void closeQuietly(ServerSocket socket) {
        try {
            if (socket != null && !socket.isClosed()) {
                socket.close();
            }
        } catch (IOException ignored) {
            // Best effort.
        }
    }

    private static final class Config {
        private String name = "Backend";
        private int port = 9001;
        private long delayMs = 0;
        private long failAfter = 0;
        private boolean reject = false;
        private boolean verbose = false;

        static Config parse(String[] args) {
            Config config = new Config();
            for (int i = 0; i < args.length; i++) {
                String arg = args[i];
                switch (arg) {
                    case "--name" -> config.name = requireValue(args, ++i, arg);
                    case "--port" -> config.port = parseInt(requireValue(args, ++i, arg), 1, 65535, arg);
                    case "--delay" -> config.delayMs = parseLong(requireValue(args, ++i, arg), 0, 30000, arg);
                    case "--fail-after" -> config.failAfter = parseLong(requireValue(args, ++i, arg), 1, Long.MAX_VALUE, arg);
                    case "--reject" -> config.reject = true;
                    case "--verbose" -> config.verbose = true;
                    case "--help", "-h" -> {
                        System.out.println("Usage: BackendServer --name Backend-A --port 9001 [--delay 0] "
                                + "[--fail-after N] [--reject] [--verbose]");
                        System.exit(0);
                    }
                    default -> throw new IllegalArgumentException("unknown option: " + arg);
                }
            }
            if (config.name.isBlank() || config.name.length() > 80) {
                throw new IllegalArgumentException("--name must be 1-80 characters");
            }
            return config;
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
                    throw new IllegalArgumentException(option + " is out of range");
                }
                return parsed;
            } catch (NumberFormatException e) {
                throw new IllegalArgumentException(option + " requires an integer");
            }
        }
    }
}
