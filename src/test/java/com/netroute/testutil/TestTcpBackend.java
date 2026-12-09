package com.netroute.testutil;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.LongAdder;

/**
 * A real TCP backend used by integration tests. It speaks the same newline-delimited
 * demo protocol as backend-demo/BackendServer.java and can be stopped and restarted
 * on the same port to test failure and recovery.
 */
public final class TestTcpBackend implements AutoCloseable {

    private final String name;
    private final AtomicInteger active = new AtomicInteger();
    private final LongAdder total = new LongAdder();
    private final Set<Socket> clients = ConcurrentHashMap.newKeySet();
    private final ExecutorService workers = Executors.newVirtualThreadPerTaskExecutor();

    private int requestedPort;
    private volatile int port;
    private volatile ServerSocket serverSocket;
    private volatile Thread acceptThread;
    private volatile boolean running;

    public TestTcpBackend(String name) {
        this(name, 0);
    }

    public TestTcpBackend(String name, int port) {
        this.name = name;
        this.requestedPort = port;
    }

    public synchronized void start() throws IOException {
        if (running) {
            return;
        }
        ServerSocket socket = new ServerSocket();
        socket.setReuseAddress(true);
        socket.bind(new InetSocketAddress("127.0.0.1", requestedPort));
        serverSocket = socket;
        port = socket.getLocalPort();
        if (requestedPort == 0) {
            requestedPort = port;
        }
        running = true;
        acceptThread = Thread.ofPlatform().daemon().name("test-backend-" + name + "-accept").start(this::acceptLoop);
    }

    private void acceptLoop() {
        ServerSocket listener = serverSocket;
        while (running && listener != null && !listener.isClosed()) {
            try {
                Socket client = listener.accept();
                clients.add(client);
                active.incrementAndGet();
                total.increment();
                workers.submit(() -> handle(client));
            } catch (IOException e) {
                if (running) {
                    break;
                }
            }
        }
    }

    private void handle(Socket socket) {
        try (Socket client = socket) {
            client.setTcpNoDelay(true);
            BufferedReader reader = new BufferedReader(
                    new InputStreamReader(client.getInputStream(), StandardCharsets.UTF_8));
            BufferedWriter writer = new BufferedWriter(
                    new OutputStreamWriter(client.getOutputStream(), StandardCharsets.UTF_8));
            String line;
            while ((line = reader.readLine()) != null) {
                String command = line.strip();
                String upper = command.toUpperCase();
                if (upper.equals("QUIT")) {
                    writer.write("BYE " + name + "\n");
                    writer.flush();
                    break;
                }
                String response;
                if (upper.equals("INFO")) {
                    response = "INFO name=" + name + " port=" + port
                            + " connections=" + total.sum()
                            + " active=" + active.get();
                } else if (upper.equals("PING")) {
                    response = "PONG " + name;
                } else if (upper.startsWith("ECHO ")) {
                    response = command;
                } else {
                    response = "ERROR unknown command";
                }
                writer.write(response);
                writer.write('\n');
                writer.flush();
            }
        } catch (IOException ignored) {
            // Expected when a test stops the backend while a connection is open.
        } finally {
            clients.remove(socket);
            active.updateAndGet(value -> value > 0 ? value - 1 : 0);
        }
    }

    /** Stops listening and closes accepted sockets, simulating a backend crash. */
    public synchronized void stop() {
        running = false;
        ServerSocket listener = serverSocket;
        if (listener != null) {
            try {
                listener.close();
            } catch (IOException ignored) {
                // Best effort.
            }
        }
        for (Socket client : clients) {
            try {
                client.close();
            } catch (IOException ignored) {
                // Best effort.
            }
        }
        clients.clear();
        serverSocket = null;
    }

    public int getPort() {
        return port;
    }

    public String getName() {
        return name;
    }

    public int getActiveConnections() {
        return active.get();
    }

    public long getTotalConnections() {
        return total.sum();
    }

    public boolean isRunning() {
        return running;
    }

    @Override
    public void close() {
        stop();
        workers.shutdownNow();
    }
}
