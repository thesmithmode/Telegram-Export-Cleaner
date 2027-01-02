package com.tcleaner.dashboard.events;

import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiConsumer;

/** Forwards Redis frames and observes command/reply boundaries. */
final class RedisCommandProxy implements AutoCloseable {
    private final ServerSocket listener;
    private final ExecutorService workers = Executors.newCachedThreadPool();
    private final Set<Socket> connections = ConcurrentHashMap.newKeySet();
    private final String host;
    private final int port;
    private final BiConsumer<String, byte[]> observer;
    private final java.util.function.Consumer<String> beforeForward;
    private final List<String> requests = new CopyOnWriteArrayList<>();
    private final AtomicReference<Throwable> failure = new AtomicReference<>();

    RedisCommandProxy(String host, int port, BiConsumer<String, byte[]> observer) throws IOException {
        this(host, port, request -> {}, observer);
    }

    RedisCommandProxy(String host, int port, java.util.function.Consumer<String> beforeForward,
                      BiConsumer<String, byte[]> observer) throws IOException {
        this.host = host;
        this.port = port;
        this.beforeForward = beforeForward;
        this.observer = observer;
        listener = new ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"));
        workers.execute(this::accept);
    }

    int port() {
        return listener.getLocalPort();
    }

    List<String> requests() {
        return List.copyOf(requests);
    }

    Throwable failure() {
        return failure.get();
    }

    private void accept() {
        while (!listener.isClosed()) {
            try {
                Socket client = listener.accept();
                connections.add(client);
                workers.execute(() -> forward(client));
            } catch (IOException e) {
                if (!listener.isClosed()) throw new IllegalStateException(e);
            }
        }
    }

    private void forward(Socket client) {
        try (client; Socket upstream = new Socket(host, port)) {
            InputStream fromClient = client.getInputStream();
            OutputStream toClient = client.getOutputStream();
            InputStream fromRedis = upstream.getInputStream();
            OutputStream toRedis = upstream.getOutputStream();
            while (true) {
                byte[] command = frame(fromClient);
                String request = new String(command, StandardCharsets.UTF_8);
                requests.add(request);
                try {
                    beforeForward.accept(request);
                } catch (Throwable ex) {
                    failure.compareAndSet(null, ex);
                    return;
                }
                toRedis.write(command);
                toRedis.flush();
                byte[] reply = frame(fromRedis);
                try {
                    observer.accept(request, reply);
                } catch (Throwable ex) {
                    failure.compareAndSet(null, ex);
                    return;
                }
                toClient.write(reply);
                toClient.flush();
            }
        } catch (IOException ignored) {
            // A closed peer ends this connection; a fresh client connection can still be accepted.
        } finally {
            connections.remove(client);
        }
    }

    private static byte[] frame(InputStream input) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        readFrame(input, bytes);
        return bytes.toByteArray();
    }

    private static void readFrame(InputStream input, ByteArrayOutputStream bytes) throws IOException {
        int type = input.read();
        if (type < 0) throw new EOFException();
        bytes.write(type);
        String line = readLine(input, bytes);
        if (type == '$' || type == '!' || type == '=') {
            int length = Integer.parseInt(line);
            if (length >= 0) {
                byte[] body = input.readNBytes(length + 2);
                if (body.length != length + 2) throw new EOFException();
                bytes.write(body);
            }
        } else if (type == '*' || type == '~' || type == '>' || type == '%' || type == '|') {
            int count = Integer.parseInt(line);
            if (type == '%' || type == '|') count *= 2;
            for (int i = 0; i < count; i++) readFrame(input, bytes);
        }
    }

    private static String readLine(InputStream input, ByteArrayOutputStream bytes) throws IOException {
        ByteArrayOutputStream line = new ByteArrayOutputStream();
        int previous = -1;
        while (true) {
            int current = input.read();
            if (current < 0) throw new EOFException();
            bytes.write(current);
            if (previous == '\r' && current == '\n') {
                byte[] contents = line.toByteArray();
                return new String(contents, 0, contents.length - 1, StandardCharsets.US_ASCII);
            }
            line.write(current);
            previous = current;
        }
    }

    @Override
    public void close() throws IOException {
        listener.close();
        for (Socket connection : connections) connection.close();
        workers.shutdownNow();
    }
}
