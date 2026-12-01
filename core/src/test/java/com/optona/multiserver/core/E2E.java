package com.optona.multiserver.core;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

/**
 * End-to-end check against a real Tomcat: two throwaway git repositories, one of them with a second branch,
 * driven through the MCP stdio bridge exactly as an AI agent would. Run with {@code gradlew :core:e2e}.
 * Arguments: Tomcat folder, multiserver-server.jar, scratch folder.
 */
public final class E2E {
    private static int failures;
    private static Process bridge;
    private static BufferedReader bridgeOut;
    private static OutputStream bridgeIn;
    private static long nextId = 1;
    private static Path home;
    private static Path serverJar;

    public static void main(String[] args) throws Exception {
        Path tomcat = Paths.get(args[0]);
        serverJar = Paths.get(args[1]);
        Path work = Paths.get(args[2]);
        home = work.resolve("home");
        if (Files.isDirectory(home)) {
            // A previous run that died half way may have left a daemon and Tomcats behind.
            try {
                openBridge();
                tool("stop_all", Json.obj());
                rpc("daemon/shutdown", Json.obj());
            } catch (Exception ignored) {
            }
            closeBridge();
            Thread.sleep(1000);
        }
        deleteTree(work);
        Files.createDirectories(home);

        Path a = repo(work.resolve("repos/app-a"), "app-a");
        Path b = repo(work.resolve("repos/app-b"), "app-b");
        git(a, "checkout", "-q", "-b", "feature-x");
        Files.write(a.resolve("web/index.html"), "app-a feature-x".getBytes(StandardCharsets.UTF_8));
        git(a, "commit", "-q", "-am", "feature");
        git(a, "checkout", "-q", "main");

        String build = "git rev-parse --abbrev-ref HEAD > web/branch.txt";
        Map<String, Object> config = Json.obj(
            "tomcats", Json.obj("default", tomcat.toString()),
            "portBase", 18100,
            "servers", List.of(
                Json.obj("name", "app-a", "repo", a.toString(), "build", build, "artifact", "web", "context", "/a",
                    "dependsOn", List.of("app-b"), "env", Json.obj("PEER_URL", "${url:app-b}"),
                    "jvmArgs", List.of("-Dmy.port=${port}")),
                Json.obj("name", "app-b", "repo", b.toString(), "build", build, "artifact", "web", "context", "/b")),
            "profiles", Json.obj("feature", Json.obj("app-a", "feature-x", "app-b", "")));
        Files.write(home.resolve(Home.CONFIG), Json.pretty(config).getBytes(StandardCharsets.UTF_8));

        try {
            openBridge();
            Map<String, Object> init = rpc("initialize", Json.obj("protocolVersion", "2025-06-18",
                "capabilities", Json.obj(), "clientInfo", Json.obj("name", "e2e", "version", "1")));
            check("initialize names the server", "mydebug-multi-server".equals(Json.str(Json.map(init, "serverInfo"), "name")));
            check("tools/list returns 9 tools", Json.list(rpc("tools/list", Json.obj()), "tools").size() == 9);

            Map<String, Object> all = tool("start_all", Json.obj("waitSeconds", 240));
            Map<String, Object> rowA = row(all, "app-a");
            Map<String, Object> rowB = row(all, "app-b");
            check("app-a is running: " + rowA, "running".equals(Json.str(rowA, "state")));
            check("app-b is running: " + rowB, "running".equals(Json.str(rowB, "state")));
            String urlA = Json.str(rowA, "url");
            String urlB = Json.str(rowB, "url");
            check("ports differ", urlA != null && urlB != null && Json.integer(rowA, "port", 0) != Json.integer(rowB, "port", 0));
            check("app-a serves main", "app-a main".equals(get(urlA + "index.html")));
            check("app-b serves main", "app-b main".equals(get(urlB + "index.html")));
            check("build ran in the repository", "main".equals(get(urlA + "branch.txt")));
            String jsp = get(urlA + "info.jsp");
            check("JSP works and sees the peer URL and its own port: " + jsp,
                jsp != null && jsp.contains("peer=" + urlB) && jsp.contains("port=" + Json.integer(rowA, "port", 0)));

            Map<String, Object> feature = tool("start_server", Json.obj("server", "app-a", "branch", "feature-x", "waitSeconds", 240));
            check("branch instance is running: " + feature, "running".equals(Json.str(feature, "state")));
            check("branch instance has its own id", "app-a@feature-x".equals(Json.str(feature, "id")));
            String urlF = Json.str(feature, "url");
            check("branch instance has its own port", urlF != null && !urlF.equals(urlA));
            check("branch serves feature-x", "app-a feature-x".equals(get(urlF + "index.html")));
            check("build ran in the worktree", "feature-x".equals(get(urlF + "branch.txt")));
            check("main is still served next to it", "app-a main".equals(get(urlA + "index.html")));
            check("the repository stayed on main", "main".equals(gitOut(a, "rev-parse", "--abbrev-ref", "HEAD")));

            Map<String, Object> status = tool("status", Json.obj());
            check("status lists three instances", Json.list(status, "servers").size() == 3);
            check("nothing is stale yet", !Json.bool(row(status, "app-a"), "stale", true));

            Files.write(a.resolve("web/index.html"), "app-a main v2".getBytes(StandardCharsets.UTF_8));
            git(a, "commit", "-q", "-am", "v2");
            Thread.sleep(5000);
            check("a new commit marks the instance stale", Json.bool(row(tool("status", Json.obj()), "app-a"), "stale", false));
            Map<String, Object> restarted = tool("restart_server", Json.obj("server", "app-a", "waitSeconds", 240));
            check("restart brings it back: " + restarted, "running".equals(Json.str(restarted, "state")));
            check("restart clears stale", !Json.bool(restarted, "stale", true));
            check("restart serves the new commit", "app-a main v2".equals(get(Json.str(restarted, "url") + "index.html")));
            check("the port survived the restart", urlA.equals(Json.str(restarted, "url")));

            String log = Json.str(tool("tail_log", Json.obj("server", "app-a", "lines", 200)), "text");
            check("tail_log returns console output", log != null && log.contains("Catalina"));

            check("unknown server is a tool error", toolError("start_server", Json.obj("server", "nope")).contains("Unknown server"));
            check("option-like branch is refused",
                toolError("start_server", Json.obj("server", "app-b", "branch", "--upload-pack=x")).contains("Invalid branch"));
            check("missing branch reports git's message",
                Json.str(tool("start_server", Json.obj("server", "app-b", "branch", "no-such-branch", "waitSeconds", 60)), "state").equals("failed"));

            // The daemon goes away, the Tomcats stay; a new daemon must find them again.
            long pidA = ((Number) restarted.get("pid")).longValue();
            rpc("daemon/shutdown", Json.obj());
            closeBridge();
            Thread.sleep(1500);
            check("Tomcat outlives the daemon", ProcessHandle.of(pidA).map(ProcessHandle::isAlive).orElse(false));
            openBridge();
            Map<String, Object> adopted = row(tool("status", Json.obj()), "app-a");
            check("a new daemon adopts the running instance: " + adopted,
                "running".equals(Json.str(adopted, "state")) && ((Number) adopted.get("pid")).longValue() == pidA);

            Map<String, Object> stopped = tool("stop_all", Json.obj());
            check("stop_all stops three: " + stopped, Json.list(stopped, "stopped").size() == 3);
            check("the adopted process ended", !ProcessHandle.of(pidA).map(ProcessHandle::isAlive).orElse(false));
            check("nothing answers any more", get(urlA + "index.html") == null && get(urlF + "index.html") == null);

            Map<String, Object> profile = tool("start_profile", Json.obj("profile", "feature", "waitSeconds", 240));
            Map<String, Object> pa = row(profile, "app-a@feature-x");
            check("profile starts app-a on feature-x: " + pa, pa != null && "running".equals(Json.str(pa, "state")));
            check("profile starts app-b", "running".equals(Json.str(row(profile, "app-b"), "state")));
            tool("stop_all", Json.obj());

            Map<String, Object> cleaned = tool("clean", Json.obj());
            check("clean removes the instances: " + cleaned, Json.list(cleaned, "removed").contains("app-a@feature-x"));
            check("clean removed the worktree", !Files.exists(home.resolve("worktrees/app-a/feature-x")));
        } finally {
            try {
                tool("stop_all", Json.obj());
                rpc("daemon/shutdown", Json.obj());
            } catch (Exception ignored) {
            }
            closeBridge();
        }
        System.out.println(failures == 0 ? "\nE2E PASSED" : "\nE2E FAILED: " + failures + " check(s)");
        System.exit(failures == 0 ? 0 : 1);
    }

    // ---- helpers ------------------------------------------------------------------------------------------------

    private static void check(String what, boolean ok) {
        System.out.println((ok ? "  ok    " : "  FAIL  ") + what);
        if (!ok) failures++;
    }

    private static Path repo(Path dir, String name) throws Exception {
        Files.createDirectories(dir.resolve("web"));
        Files.write(dir.resolve("web/index.html"), (name + " main").getBytes(StandardCharsets.UTF_8));
        Files.write(dir.resolve("web/info.jsp"),
            "peer=<%= System.getenv(\"PEER_URL\") %> port=<%= System.getProperty(\"my.port\") %>".getBytes(StandardCharsets.UTF_8));
        Files.write(dir.resolve(".gitignore"), "web/branch.txt\n".getBytes(StandardCharsets.UTF_8));
        git(dir, "init", "-q", "-b", "main");
        git(dir, "add", ".");
        git(dir, "commit", "-q", "-m", "init");
        return dir;
    }

    private static void git(Path dir, String... args) throws Exception {
        gitOut(dir, args);
    }

    private static String gitOut(Path dir, String... args) throws Exception {
        List<String> cmd = new ArrayList<>(List.of("git", "-c", "user.name=e2e", "-c", "user.email=e2e@example.invalid",
            "-c", "commit.gpgsign=false", "-c", "core.autocrlf=false"));
        cmd.addAll(List.of(args));
        Exec.Result r = Exec.run(dir, 60, cmd.toArray(new String[0]));
        if (!r.ok()) throw new IOException("git " + String.join(" ", args) + ": " + r.out);
        return r.out;
    }

    private static void openBridge() throws IOException {
        String java = Paths.get(System.getProperty("java.home"), "bin", "java").toString();
        bridge = new ProcessBuilder(java, "-Dmultiserver.home=" + home, "-jar", serverJar.toString(), "mcp")
            .redirectError(ProcessBuilder.Redirect.INHERIT).start();
        bridgeOut = new BufferedReader(new InputStreamReader(bridge.getInputStream(), StandardCharsets.UTF_8));
        bridgeIn = bridge.getOutputStream();
    }

    private static void closeBridge() {
        if (bridge != null) bridge.destroyForcibly();
        bridge = null;
    }

    private static Map<String, Object> rpc(String method, Map<String, Object> params) throws IOException {
        long id = nextId++;
        bridgeIn.write((Json.write(Json.obj("jsonrpc", "2.0", "id", id, "method", method, "params", params)) + "\n")
            .getBytes(StandardCharsets.UTF_8));
        bridgeIn.flush();
        String line = bridgeOut.readLine();
        if (line == null) throw new IOException("bridge closed");
        Map<String, Object> response = Json.parseObject(line);
        if (response.get("error") != null) throw new IOException("rpc error: " + response.get("error"));
        return Json.map(response, "result");
    }

    @SuppressWarnings("unchecked")
    private static String toolText(String name, Map<String, Object> arguments, boolean expectError) throws IOException {
        Map<String, Object> result = rpc("tools/call", Json.obj("name", name, "arguments", arguments));
        String text = Json.str((Map<String, Object>) Json.list(result, "content").get(0), "text");
        if (Json.bool(result, "isError", false) != expectError) throw new IOException(name + " -> " + text);
        return text;
    }

    private static Map<String, Object> tool(String name, Map<String, Object> arguments) throws IOException {
        return Json.parseObject(toolText(name, arguments, false));
    }

    private static String toolError(String name, Map<String, Object> arguments) throws IOException {
        return toolText(name, arguments, true);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> row(Map<String, Object> result, String id) {
        for (Object o : Json.list(result, "servers")) {
            Map<String, Object> m = (Map<String, Object>) o;
            if (id.equals(m.get("id"))) return m;
        }
        return new LinkedHashMap<>();
    }

    private static String get(String url) {
        if (url == null) return null;
        try {
            HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
            c.setConnectTimeout(2000);
            c.setReadTimeout(10000);
            if (c.getResponseCode() != 200) return "HTTP " + c.getResponseCode();
            try (InputStream in = c.getInputStream()) {
                return new String(in.readAllBytes(), StandardCharsets.UTF_8).trim();
            }
        } catch (IOException e) {
            return null;
        }
    }

    private static void deleteTree(Path dir) throws IOException {
        if (!Files.exists(dir)) return;
        try (Stream<Path> walk = Files.walk(dir)) {
            for (Path p : (Iterable<Path>) walk.sorted(Comparator.reverseOrder())::iterator) {
                p.toFile().setWritable(true);
                Files.delete(p);
            }
        }
    }
}
