package com.tcleaner.bot;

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
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/** Forwards Redis wire frames unchanged, dropping one successful script reply after Redis sends it. */
public final class RedisReplyDropProxy implements AutoCloseable {
    private final ServerSocket listener;
    private final ExecutorService workers = Executors.newCachedThreadPool();
    private final Set<Socket> connections = ConcurrentHashMap.newKeySet();
    private final String host;
    private final int port;
    private final String taskId;
    private final boolean closeOnDrop;
    private final Runnable afterReply;
    private final AtomicBoolean dropped = new AtomicBoolean();
    private final AtomicInteger commands = new AtomicInteger();

    RedisReplyDropProxy(String host, int port, String taskId) throws IOException {
        this(host, port, taskId, false);
    }

    public RedisReplyDropProxy(String host, int port, String taskId, boolean closeOnDrop) throws IOException {
        this(host, port, taskId, closeOnDrop, null);
    }

    RedisReplyDropProxy(String host, int port, String taskId, Runnable afterReply) throws IOException {
        this(host, port, taskId, false, afterReply);
    }

    private RedisReplyDropProxy(String host, int port, String taskId, boolean closeOnDrop, Runnable afterReply) throws IOException {
        this.afterReply = afterReply;
        this.closeOnDrop = closeOnDrop;
        this.host = host;
        this.port = port;
        this.taskId = taskId;
        listener = new ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"));
        workers.execute(this::accept);
    }

    public int port() {
        return listener.getLocalPort();
    }

    int commands() {
        return commands.get();
    }

    public boolean dropped() {
        return dropped.get();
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
                commands.incrementAndGet();
                toRedis.write(command);
                toRedis.flush();
                byte[] reply = frame(fromRedis);
                String request = new String(command, StandardCharsets.UTF_8);
                if ((request.contains("\r\nEVAL\r\n") || request.contains("\r\nEVALSHA\r\n"))
                        && request.contains(taskId) && reply[0] != '-' && reply[0] != '!'
                        && dropped.compareAndSet(false, true)) {
                    if (afterReply != null) {
                        afterReply.run();
                    } else {
                        if (closeOnDrop) listener.close();
                        return;
                    }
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
