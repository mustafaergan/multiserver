package com.optona.multiserver.core;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.math.BigInteger;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * The one background process per user that owns the Tomcat instances. It listens on a random loopback port;
 * the port and a random token are written to daemon.json in the home folder, readable by the same user only as
 * far as the folder's permissions go. A client sends the token as its first line, then JSON-RPC lines.
 */
public final class Daemon {
    static final String FILE = "daemon.json";
    private static final long IDLE_EXIT_MS = 10 * 60 * 1000L;

    private Daemon() {
    }

    public static void run(Path home) throws IOException {
        Files.createDirectories(home);
        FileChannel lockFile = FileChannel.open(home.resolve("daemon.lock"), StandardOpenOption.CREATE, StandardOpenOption.WRITE);
        FileLock lock = lockFile.tryLock();
        if (lock == null) {
            System.err.println("MyDebug Multi Server is already running for " + home);
            return;
        }

        Manager manager = new Manager(home);
        String token = new BigInteger(160, new SecureRandom()).toString(32);
        ServerSocket server = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
        Path file = home.resolve(FILE);
        Runnable exit = () -> {
            try {
                Files.deleteIfExists(file);
            } catch (IOException ignored) {
            }
            // Running Tomcats are left alone; the next daemon finds them through their instance.json.
            Runtime.getRuntime().halt(0);
        };
        Mcp mcp = new Mcp(manager, () -> new Thread(() -> {
            sleep(300);
            exit.run();
        }).start());

        Path tmp = home.resolve(FILE + ".tmp");
        Files.write(tmp, Json.pretty(Json.obj("port", server.getLocalPort(), "token", token,
            "pid", ProcessHandle.current().pid(), "version", Mcp.version())).getBytes(StandardCharsets.UTF_8));
        Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
        System.out.println("MyDebug Multi Server " + Mcp.version() + " listening on 127.0.0.1:" + server.getLocalPort() + ", home " + home);

        AtomicInteger connections = new AtomicInteger();
        Thread idle = new Thread(() -> {
            long quietSince = System.currentTimeMillis();
            while (true) {
                sleep(30_000);
                if (connections.get() > 0 || manager.activeCount() > 0) quietSince = System.currentTimeMillis();
                else if (System.currentTimeMillis() - quietSince > IDLE_EXIT_MS) exit.run();
            }
        }, "multiserver-idle");
        idle.setDaemon(true);
        idle.start();

        byte[] expected = token.getBytes(StandardCharsets.UTF_8);
        while (true) {
            Socket socket = server.accept();
            Thread t = new Thread(() -> {
                connections.incrementAndGet();
                try {
                    serve(socket, expected, mcp);
                } finally {
                    connections.decrementAndGet();
                }
            }, "multiserver-client");
            t.setDaemon(true);
            t.start();
        }
    }

    private static void serve(Socket socket, byte[] token, Mcp mcp) {
        try (Socket s = socket;
             BufferedReader in = new BufferedReader(new InputStreamReader(s.getInputStream(), StandardCharsets.UTF_8));
             OutputStream out = s.getOutputStream()) {
            String first = in.readLine();
            if (first == null || !MessageDigest.isEqual(first.trim().getBytes(StandardCharsets.UTF_8), token)) return;
            String line;
            while ((line = in.readLine()) != null) {
                if (line.trim().isEmpty()) continue;
                String response = mcp.handle(line);
                if (response != null) {
                    out.write((response + "\n").getBytes(StandardCharsets.UTF_8));
                    out.flush();
                }
            }
        } catch (IOException ignored) {
            // The client went away.
        }
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
