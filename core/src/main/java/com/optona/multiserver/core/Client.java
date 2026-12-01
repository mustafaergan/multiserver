package com.optona.multiserver.core;

import java.io.BufferedReader;
import java.io.Closeable;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.Socket;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** A connection to the daemon; starts the daemon first when none is running. */
public final class Client implements Closeable {
    private final Socket socket;
    private final BufferedReader reader;
    private final OutputStream out;
    private long nextId = 1;

    private Client(Socket socket) throws IOException {
        this.socket = socket;
        this.reader = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));
        this.out = socket.getOutputStream();
    }

    /**
     * @param serverJar the jar (or classes folder) holding this class, used to start the daemon; null to find it
     *                  from the class itself, which does not work under every plugin class loader
     */
    public static Client connect(Path home, Path serverJar) throws IOException {
        Client c = tryConnect(home);
        if (c != null) return c;
        spawnDaemon(home, serverJar != null ? serverJar : ownLocation());
        long deadline = System.currentTimeMillis() + 20_000;
        while (System.currentTimeMillis() < deadline) {
            c = tryConnect(home);
            if (c != null) return c;
            try {
                Thread.sleep(200);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException("Interrupted");
            }
        }
        throw new IOException("The MyDebug Multi Server daemon did not start; see " + home.resolve("daemon.log"));
    }

    private static Client tryConnect(Path home) {
        Path file = home.resolve(Daemon.FILE);
        if (!Files.isRegularFile(file)) return null;
        Client c = null;
        try {
            Map<String, Object> info = Json.parseObject(new String(Files.readAllBytes(file), StandardCharsets.UTF_8));
            Socket s = new Socket(InetAddress.getLoopbackAddress(), Json.integer(info, "port", 0));
            c = new Client(s);
            c.out.write((Json.str(info, "token") + "\n").getBytes(StandardCharsets.UTF_8));
            // A ping proves the token was accepted: the daemon closes the connection otherwise.
            s.setSoTimeout(5000);
            c.request("ping", new LinkedHashMap<>());
            s.setSoTimeout(0);
            return c;
        } catch (IOException | RuntimeException e) {
            if (c != null) c.close();
            return null;
        }
    }

    private static Path ownLocation() throws IOException {
        try {
            return Paths.get(Client.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        } catch (URISyntaxException | RuntimeException e) {
            throw new IOException("Cannot locate the server jar: " + e);
        }
    }

    private static void spawnDaemon(Path home, Path serverJar) throws IOException {
        Files.createDirectories(home);
        String java = Paths.get(System.getProperty("java.home"), "bin", Home.windows() ? "java.exe" : "java").toString();
        ProcessBuilder pb = new ProcessBuilder(List.of(java, "-Dmultiserver.home=" + home, "-cp", serverJar.toString(),
            Main.class.getName(), "daemon"));
        pb.redirectErrorStream(true);
        pb.redirectOutput(ProcessBuilder.Redirect.appendTo(home.resolve("daemon.log").toFile()));
        pb.redirectInput(ProcessBuilder.Redirect.from(new File(Home.windows() ? "NUL" : "/dev/null")));
        pb.start();
    }

    /** Sends one JSON-RPC request and returns its "result"; throws when the daemon answers with an error. */
    public synchronized Map<String, Object> request(String method, Map<String, Object> params) throws IOException {
        long id = nextId++;
        out.write((Json.write(Json.obj("jsonrpc", "2.0", "id", id, "method", method, "params", params)) + "\n")
            .getBytes(StandardCharsets.UTF_8));
        out.flush();
        String line = reader.readLine();
        if (line == null) throw new IOException("The daemon closed the connection");
        Map<String, Object> response = Json.parseObject(line);
        if (response.get("error") != null) throw new IOException(Json.str(Json.map(response, "error"), "message"));
        return Json.map(response, "result");
    }

    /** Calls a tool; returns its JSON result, or throws {@link ToolException} with the tool's message. */
    public Map<String, Object> call(String tool, Map<String, Object> arguments) throws IOException {
        Map<String, Object> result = request("tools/call", Json.obj("name", tool, "arguments", arguments));
        List<Object> content = Json.list(result, "content");
        @SuppressWarnings("unchecked")
        String text = content.isEmpty() ? "" : Json.str((Map<String, Object>) content.get(0), "text");
        if (Json.bool(result, "isError", false)) throw new ToolException(text);
        return Json.parseObject(text);
    }

    InputStream rawIn() throws IOException {
        return socket.getInputStream();
    }

    OutputStream rawOut() {
        return out;
    }

    @Override
    public void close() {
        try {
            socket.close();
        } catch (IOException ignored) {
        }
    }
}
