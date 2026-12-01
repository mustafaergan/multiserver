package com.optona.multiserver.core;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.util.Map;

/**
 * One Tomcat of one server on one branch. Its id is the server name for the repository folder itself and
 * {@code name@branch} for a branch running from a git worktree. Fields are guarded by the manager's lock.
 */
final class Instance {
    enum State {
        STOPPED, BUILDING, STARTING, RUNNING, STOPPING, FAILED;

        boolean active() {
            return this == BUILDING || this == STARTING || this == RUNNING || this == STOPPING;
        }
    }

    final String id;
    String server;
    /** The branch asked for, or null when the instance runs the repository folder as it is. */
    String branch;
    Path workDir;
    State state = State.STOPPED;
    String error;
    String context;
    int httpPort;
    int shutdownPort;
    int debugPort;
    boolean debug;
    String shutdownKey;
    long pid;
    /** Start time of the process, to tell it from an unrelated process that later got the same pid. */
    long pidStart;
    String startedBranch;
    String startedCommit;
    long startedAt;
    int httpStatus;

    /** Bumped by every start and stop; a background job gives up when its number is no longer current. */
    long generation;
    ProcessHandle handle;
    Process buildProcess;

    Instance(String id) {
        this.id = id;
    }

    Path dir(Path home) {
        return home.resolve("instances").resolve(id.replace('@', '+'));
    }

    Path base(Path home) {
        return dir(home).resolve("base");
    }

    Path consoleLog(Path home) {
        return base(home).resolve("logs").resolve("console.log");
    }

    Path buildLog(Path home) {
        return dir(home).resolve("build.log");
    }

    void save(Path home) {
        Map<String, Object> m = Json.obj(
            "id", id, "server", server, "branch", branch,
            "workDir", workDir == null ? null : workDir.toString(),
            "state", state.name(), "error", error, "context", context,
            "httpPort", httpPort, "shutdownPort", shutdownPort, "debugPort", debugPort, "debug", debug,
            "shutdownKey", shutdownKey, "pid", pid, "pidStart", pidStart,
            "startedBranch", startedBranch, "startedCommit", startedCommit, "startedAt", startedAt);
        try {
            Path dir = dir(home);
            Files.createDirectories(dir);
            Path tmp = dir.resolve("instance.json.tmp");
            Files.write(tmp, Json.pretty(m).getBytes(StandardCharsets.UTF_8));
            Files.move(tmp, dir.resolve("instance.json"), StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException e) {
            // The record only matters after a daemon restart; the running state is unaffected.
        }
    }

    static Instance read(Path file) throws IOException {
        Map<String, Object> m = Json.parseObject(new String(Files.readAllBytes(file), StandardCharsets.UTF_8));
        Instance i = new Instance(Json.str(m, "id"));
        i.server = Json.str(m, "server");
        i.branch = Json.str(m, "branch");
        String w = Json.str(m, "workDir");
        i.workDir = w == null ? null : Paths.get(w);
        i.state = State.valueOf(Json.str(m, "state"));
        i.error = Json.str(m, "error");
        i.context = Json.str(m, "context");
        i.httpPort = Json.integer(m, "httpPort", 0);
        i.shutdownPort = Json.integer(m, "shutdownPort", 0);
        i.debugPort = Json.integer(m, "debugPort", 0);
        i.debug = Json.bool(m, "debug", false);
        i.shutdownKey = Json.str(m, "shutdownKey");
        i.pid = number(m, "pid");
        i.pidStart = number(m, "pidStart");
        i.startedBranch = Json.str(m, "startedBranch");
        i.startedCommit = Json.str(m, "startedCommit");
        i.startedAt = number(m, "startedAt");
        return i;
    }

    private static long number(Map<String, Object> m, String key) {
        Object v = m.get(key);
        return v instanceof Number ? ((Number) v).longValue() : 0;
    }
}
