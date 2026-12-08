package com.optona.multiserver.core;

import com.optona.multiserver.core.Config.ServerDef;
import com.optona.multiserver.core.Instance.State;

import java.io.IOException;
import java.io.RandomAccessFile;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Starts, stops and reports the Tomcat instances. Public methods return plain maps ready to be sent as JSON.
 * Short state changes happen under this object's lock; builds and start-up run on background threads.
 */
public final class Manager {
    private static final long GIT_CACHE_MS = 4000;
    private static final int MAX_WAIT_SECONDS = 300;
    private static final Pattern PLACEHOLDER = Pattern.compile("\\$\\{(port|url|debugPort|branch)(?::([A-Za-z0-9._-]+))?}");

    private final Path home;
    private final Map<String, Instance> instances = new LinkedHashMap<>();
    private final Map<Path, Git.Info> gitCache = new ConcurrentHashMap<>();
    private final SecureRandom random = new SecureRandom();
    private final ExecutorService jobs = Executors.newCachedThreadPool(r -> {
        Thread t = new Thread(r, "multiserver-job");
        t.setDaemon(true);
        return t;
    });

    public Manager(Path home) {
        this.home = home;
        restore();
    }

    // ---- queries ------------------------------------------------------------------------------------------------

    public synchronized int activeCount() {
        int n = 0;
        for (Instance i : instances.values()) if (i.state.active()) n++;
        return n;
    }

    /** Every configured server (started or not) plus the extra branch instances. */
    public Map<String, Object> status() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("configFile", home.resolve(Home.CONFIG).toString());
        Config cfg;
        try {
            cfg = Config.load(home);
        } catch (ToolException e) {
            out.put("configError", e.getMessage());
            cfg = null;
        }
        List<Object> rows = new ArrayList<>();
        synchronized (this) {
            Set<String> seen = new HashSet<>();
            if (cfg != null) {
                for (ServerDef def : cfg.servers.values()) {
                    Instance inst = instances.get(def.name);
                    seen.add(def.name);
                    rows.add(inst != null ? describe(inst) : describeUnstarted(def));
                }
                if (!cfg.profiles.isEmpty()) out.put("profiles", cfg.profiles);
            }
            for (Instance inst : instances.values()) if (seen.add(inst.id)) rows.add(describe(inst));
        }
        out.put("servers", rows);
        if (cfg != null && cfg.servers.isEmpty()) {
            out.put("hint", "No servers are configured yet. Add them to " + out.get("configFile"));
        }
        return out;
    }

    public Map<String, Object> tailLog(String server, String branch, int lines, String which) {
        Instance inst = find(server, branch);
        boolean build = "build".equalsIgnoreCase(which);
        Path file = build ? inst.buildLog(home) : inst.consoleLog(home);
        return Json.obj("id", inst.id, "log", build ? "build" : "console", "file", file.toString(),
            "text", tail(file, Math.max(1, Math.min(lines <= 0 ? 80 : lines, 1000))));
    }

    // ---- commands -----------------------------------------------------------------------------------------------

    public Map<String, Object> start(String server, String branch, int waitSeconds) {
        Config cfg = Config.load(home);
        Map<String, String> peers = new LinkedHashMap<>();
        Instance inst = begin(cfg, cfg.server(server), branch, peers);
        await(List.of(inst), waitSeconds);
        return describeLocked(inst);
    }

    public Map<String, Object> startProfile(String profile, int waitSeconds) {
        Config cfg = Config.load(home);
        Map<String, String> targets = cfg.profiles.get(profile);
        if (targets == null) {
            throw new ToolException("Unknown profile \"" + profile + "\". Profiles: "
                + (cfg.profiles.isEmpty() ? "none" : String.join(", ", cfg.profiles.keySet())));
        }
        return startMany(cfg, targets, waitSeconds);
    }

    public Map<String, Object> startAll(int waitSeconds) {
        Config cfg = Config.load(home);
        Map<String, String> targets = new LinkedHashMap<>();
        for (String name : cfg.servers.keySet()) targets.put(name, "");
        return startMany(cfg, targets, waitSeconds);
    }

    public Map<String, Object> stop(String server, String branch) {
        Instance inst = find(server, branch);
        stopInstance(inst);
        return describeLocked(inst);
    }

    public Map<String, Object> restart(String server, String branch, int waitSeconds) {
        Instance inst = find(server, branch);
        stopInstance(inst);
        return start(inst.server, inst.branch, waitSeconds);
    }

    public Map<String, Object> stopAll() {
        List<Instance> all;
        synchronized (this) {
            all = new ArrayList<>(instances.values());
        }
        List<Object> stopped = new ArrayList<>();
        for (Instance inst : all) {
            boolean active;
            synchronized (this) {
                active = inst.state.active();
            }
            if (active) {
                stopInstance(inst);
                stopped.add(inst.id);
            }
        }
        return Json.obj("stopped", stopped);
    }

    /** Deletes the folders of instances that are not running and removes their worktrees when git allows it. */
    public Map<String, Object> clean() {
        Config cfg = Config.load(home);
        List<Instance> idle = new ArrayList<>();
        synchronized (this) {
            for (Instance i : instances.values()) if (!i.state.active()) idle.add(i);
        }
        List<Object> removed = new ArrayList<>();
        List<Object> kept = new ArrayList<>();
        for (Instance inst : idle) {
            String problem = null;
            try {
                if (inst.branch != null && inst.workDir != null && Files.isDirectory(inst.workDir)) {
                    ServerDef def = cfg.servers.get(inst.server);
                    problem = def == null
                        ? "server is no longer in the configuration; remove the worktree by hand: " + inst.workDir
                        : Git.removeWorktree(def.repoPath(), inst.workDir);
                }
                if (problem == null) deleteTree(inst.dir(home));
            } catch (IOException | ToolException e) {
                problem = e.getMessage();
            }
            if (problem == null) {
                synchronized (this) {
                    if (!inst.state.active()) instances.remove(inst.id);
                }
                removed.add(inst.id);
            } else {
                kept.add(Json.obj("id", inst.id, "reason", problem));
            }
        }
        return Json.obj("removed", removed, "kept", kept);
    }

    // ---- starting -----------------------------------------------------------------------------------------------

    private Map<String, Object> startMany(Config cfg, Map<String, String> targets, int waitSeconds) {
        List<String> order = dependencyOrder(cfg, targets.keySet());
        // Resolve everything first so a bad name or branch fails the call before anything starts.
        Map<String, Instance> resolved = new LinkedHashMap<>();
        synchronized (this) {
            for (String name : order) resolved.put(name, resolve(cfg, cfg.server(name), targets.get(name)));
        }
        Set<String> neededByOthers = new HashSet<>();
        for (String name : order) neededByOthers.addAll(cfg.server(name).dependsOn);
        long deadline = System.currentTimeMillis() + Math.max(0, Math.min(waitSeconds, MAX_WAIT_SECONDS)) * 1000L;
        Future<?> started = jobs.submit(() -> {
            for (String name : order) {
                try {
                    Instance inst = begin(cfg, cfg.server(name), targets.get(name), targets);
                    if (neededByOthers.contains(name)) await(List.of(inst), cfg.startTimeoutSeconds + 60);
                } catch (RuntimeException e) {
                    Instance inst = resolved.get(name);
                    synchronized (this) {
                        if (!inst.state.active()) fail(inst, inst.generation, e.getMessage());
                    }
                }
            }
        });
        try {
            // First until every server has been handed off, then until none is still building or starting.
            started.get(Math.max(1, deadline - System.currentTimeMillis()), TimeUnit.MILLISECONDS);
            await(new ArrayList<>(resolved.values()), (int) Math.max(0, (deadline - System.currentTimeMillis()) / 1000));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (ExecutionException | TimeoutException ignored) {
            // Still in progress; the caller sees the current states and asks again with "status".
        }
        List<Object> rows = new ArrayList<>();
        synchronized (this) {
            for (Instance inst : resolved.values()) rows.add(describe(inst));
        }
        return Json.obj("servers", rows);
    }

    /** Dependencies first; servers outside the requested set are not pulled in. */
    private static List<String> dependencyOrder(Config cfg, Set<String> names) {
        List<String> order = new ArrayList<>();
        Set<String> visiting = new LinkedHashSet<>();
        for (String n : names) visit(cfg, n, names, visiting, order);
        return order;
    }

    private static void visit(Config cfg, String name, Set<String> names, Set<String> visiting, List<String> order) {
        if (order.contains(name)) return;
        if (!visiting.add(name)) throw new ToolException("\"dependsOn\" forms a cycle through " + name);
        for (String d : cfg.server(name).dependsOn) if (names.contains(d)) visit(cfg, d, names, visiting, order);
        visiting.remove(name);
        order.add(name);
    }

    /** Marks the instance as starting and hands the slow part to a background thread. */
    private Instance begin(Config cfg, ServerDef def, String branch, Map<String, String> peers) {
        synchronized (this) {
            Instance inst = resolve(cfg, def, branch);
            if (inst.state.active()) return inst;
            if (activeCount() >= cfg.maxInstances) {
                throw new ToolException("The limit of " + cfg.maxInstances + " running instances is reached (\"maxInstances\" in "
                    + cfg.file + "). Stop one first.");
            }
            long generation = ++inst.generation;
            inst.state = State.BUILDING;
            inst.error = null;
            inst.httpStatus = 0;
            inst.context = def.context;
            inst.save(home);
            jobs.submit(() -> run(cfg, def, inst, peers, generation));
            return inst;
        }
    }

    /** Finds or creates the record for a server on a branch. Call with the lock held. */
    private Instance resolve(Config cfg, ServerDef def, String branch) {
        Path repo = def.repoPath();
        boolean own = branch == null || branch.isEmpty();
        if (!own) {
            Git.checkBranchName(branch);
            String current = git(repo).branch;
            if (current == null) {
                throw new ToolException("\"" + def.name + "\" is not a git repository (or git is not installed), so a branch cannot be chosen");
            }
            own = branch.equals(current);
        }
        String id = own ? def.name : def.name + "@" + Git.sanitize(branch);
        Instance inst = instances.get(id);
        if (inst == null) {
            inst = new Instance(id);
            instances.put(id, inst);
        }
        if (!own && inst.branch != null && !inst.branch.equals(branch)) {
            // "feature/x" and "feature_x" share a folder name; reusing the worktree would serve the other branch.
            throw new ToolException("Branch \"" + branch + "\" maps to the same instance as \"" + inst.branch + "\" ("
                + id + "). " + (inst.state.active() ? "Stop it, then run clean first." : "Run clean first."));
        }
        inst.server = def.name;
        if (!inst.state.active()) {
            inst.branch = own ? null : branch;
            inst.workDir = own ? repo : home.resolve("worktrees").resolve(def.name).resolve(Git.sanitize(branch));
            if (inst.context == null) inst.context = def.context;
        }
        return inst;
    }

    private void run(Config cfg, ServerDef def, Instance inst, Map<String, String> peers, long generation) {
        try {
            if (inst.branch != null) Git.addWorktree(def.repoPath(), inst.workDir, inst.branch);
            gitCache.remove(inst.workDir);
            build(cfg, def, inst, generation);
            if (!launch(cfg, def, inst, peers, generation)) return;
            waitUntilServing(cfg, inst, generation);
        } catch (Exception e) {
            String message = e instanceof ToolException ? e.getMessage() : e.toString();
            synchronized (this) {
                fail(inst, generation, message);
            }
        }
    }

    private void build(Config cfg, ServerDef def, Instance inst, long generation) throws Exception {
        if (def.build == null || def.build.trim().isEmpty()) return;
        Path log = inst.buildLog(home);
        Files.createDirectories(log.getParent());
        List<String> command;
        if (Home.windows()) {
            // The command goes through a script file: Java's argument quoting and cmd.exe's do not agree on quotes.
            Path script = inst.dir(home).resolve("build.cmd");
            Files.write(script, ("@echo off\r\n" + def.build + "\r\n").getBytes(StandardCharsets.UTF_8));
            command = List.of("cmd.exe", "/d", "/c", script.toString());
        } else {
            command = List.of("sh", "-c", def.build);
        }
        ProcessBuilder pb = new ProcessBuilder(command).directory(inst.workDir.toFile())
            .redirectErrorStream(true).redirectOutput(log.toFile());
        if (def.javaHome != null || cfg.javaHome != null) pb.environment().put("JAVA_HOME", def.javaHomePath(cfg).toString());
        pb.environment().put("MULTISERVER_BRANCH", inst.branch == null ? "" : inst.branch);
        Process p;
        synchronized (this) {
            if (inst.generation != generation) return;
            p = pb.start();
            inst.buildProcess = p;
        }
        p.getOutputStream().close();
        boolean finished = p.waitFor(def.buildTimeoutMinutes, TimeUnit.MINUTES);
        if (!finished) kill(p.toHandle());
        synchronized (this) {
            if (inst.buildProcess == p) inst.buildProcess = null;
            if (inst.generation != generation) return;
        }
        if (!finished) throw new ToolException("Build timed out after " + def.buildTimeoutMinutes + " minutes: " + def.build);
        if (p.exitValue() != 0) {
            throw new ToolException("Build failed (exit code " + p.exitValue() + "): " + def.build + "\n" + tail(log, 25));
        }
    }

    /** Returns false when the start was cancelled meanwhile. */
    private boolean launch(Config cfg, ServerDef def, Instance inst, Map<String, String> peers, long generation) throws Exception {
        Path tomcatHome = def.tomcatHome(cfg);
        Path javaHome = def.javaHomePath(cfg);
        Path artifact = inst.workDir.resolve(def.artifact).normalize();
        if (!Files.exists(artifact)) {
            throw new ToolException("Artifact not found: " + artifact + (def.build == null ? " (no \"build\" command is set)" : ""));
        }
        List<String> jvmArgs = new ArrayList<>();
        Map<String, String> env = new LinkedHashMap<>();
        synchronized (this) {
            if (inst.generation != generation) return false;
            assignPorts(cfg, def, inst);
            inst.shutdownKey = new BigInteger(120, random).toString(32);
            inst.context = def.context;
            for (String a : def.jvmArgs) jvmArgs.add(expand(a, cfg, inst, peers));
            for (Map.Entry<String, String> e : def.env.entrySet()) env.put(e.getKey(), expand(e.getValue(), cfg, inst, peers));
            inst.state = State.STARTING;
            inst.save(home);
        }
        Path base = inst.base(home);
        Tomcat.prepareBase(base, tomcatHome, artifact, def, inst);
        ProcessBuilder pb = new ProcessBuilder(Tomcat.command(javaHome, tomcatHome, base, jvmArgs, inst.debug ? inst.debugPort : 0))
            .directory(base.toFile()).redirectErrorStream(true).redirectOutput(inst.consoleLog(home).toFile());
        pb.environment().putAll(env);
        pb.environment().put("MULTISERVER_PORT", String.valueOf(inst.httpPort));
        pb.environment().put("MULTISERVER_BRANCH", inst.branch == null ? "" : inst.branch);
        Git.Info info = Git.info(inst.workDir);
        Process p = pb.start();
        p.getOutputStream().close();
        synchronized (this) {
            if (inst.generation != generation) {
                kill(p.toHandle());
                return false;
            }
            inst.handle = p.toHandle();
            inst.pid = p.pid();
            inst.pidStart = startTime(inst.handle);
            inst.startedBranch = info.branch;
            inst.startedCommit = info.commit;
            inst.startedAt = System.currentTimeMillis();
            inst.save(home);
        }
        p.onExit().thenRun(() -> exited(inst, generation, "Tomcat exited with code " + p.exitValue()));
        return true;
    }

    private void waitUntilServing(Config cfg, Instance inst, long generation) throws InterruptedException {
        long deadline = System.currentTimeMillis() + cfg.startTimeoutSeconds * 1000L;
        String url = "http://127.0.0.1:" + inst.httpPort + inst.context + "/";
        while (System.currentTimeMillis() < deadline) {
            synchronized (this) {
                if (inst.generation != generation || inst.state != State.STARTING) return;
            }
            int status = Tomcat.probe(url);
            if (status > 0) {
                synchronized (this) {
                    if (inst.generation == generation && inst.state == State.STARTING) {
                        inst.state = State.RUNNING;
                        inst.httpStatus = status;
                        inst.save(home);
                    }
                }
                return;
            }
            Thread.sleep(400);
        }
        ProcessHandle h;
        synchronized (this) {
            if (inst.generation != generation || inst.state != State.STARTING) return;
            h = inst.handle;
            fail(inst, generation, "Tomcat did not answer on port " + inst.httpPort + " within " + cfg.startTimeoutSeconds
                + " s (\"startTimeoutSeconds\"); it was stopped.\n" + tail(inst.consoleLog(home), 25));
        }
        if (h != null) kill(h);
    }

    private synchronized void exited(Instance inst, long generation, String message) {
        if (inst.generation != generation) return;
        if (inst.state == State.STARTING || inst.state == State.RUNNING) {
            fail(inst, generation, message + "\n" + tail(inst.consoleLog(home), 25));
        }
    }

    /** Call with the lock held. */
    private void fail(Instance inst, long generation, String message) {
        if (inst.generation != generation) return;
        inst.state = State.FAILED;
        inst.error = message;
        inst.pid = 0;
        inst.handle = null;
        inst.save(home);
    }

    /** Call with the lock held. A fixed "port" applies to the repository instance only; branches get free ports. */
    private void assignPorts(Config cfg, ServerDef def, Instance inst) {
        Set<Integer> reserved = reservedPorts(inst);
        if (def.port > 0 && inst.branch == null) {
            if (reserved.contains(def.port) || !Ports.free(def.port)) {
                throw new ToolException("Port " + def.port + " set for \"" + def.name + "\" is in use");
            }
            inst.httpPort = def.port;
        } else if (inst.httpPort <= 0 || reserved.contains(inst.httpPort) || !Ports.free(inst.httpPort)) {
            inst.httpPort = Ports.allocate(cfg.portBase, reserved);
        }
        reserved.add(inst.httpPort);
        if (inst.shutdownPort <= 0 || reserved.contains(inst.shutdownPort) || !Ports.free(inst.shutdownPort)) {
            inst.shutdownPort = Ports.allocate(cfg.portBase + 1000, reserved);
        }
        reserved.add(inst.shutdownPort);
        inst.debug = def.debug;
        if (inst.debugPort <= 0 || reserved.contains(inst.debugPort) || !Ports.free(inst.debugPort)) {
            inst.debugPort = Ports.allocate(cfg.portBase + 1000, reserved);
        }
    }

    private Set<Integer> reservedPorts(Instance except) {
        Set<Integer> ports = new HashSet<>();
        for (Instance i : instances.values()) {
            if (i == except) continue;
            ports.add(i.httpPort);
            ports.add(i.shutdownPort);
            ports.add(i.debugPort);
        }
        return ports;
    }

    /**
     * Replaces ${port}, ${url}, ${debugPort}, ${branch} and their ${port:other-server} forms in "env" and "jvmArgs".
     * Another server's port is reserved on first mention, so services can be told about each other in any order.
     */
    private String expand(String value, Config cfg, Instance self, Map<String, String> peers) {
        Matcher m = PLACEHOLDER.matcher(value);
        StringBuilder out = new StringBuilder();
        while (m.find()) {
            Instance target = self;
            if (m.group(2) != null && !m.group(2).equals(self.server)) {
                ServerDef other = cfg.server(m.group(2));
                target = resolve(cfg, other, peers.get(other.name));
                if (target.httpPort <= 0) {
                    target.httpPort = other.port > 0 && target.branch == null
                        ? other.port : Ports.allocate(cfg.portBase, reservedPorts(target));
                    target.save(home);
                }
            }
            String replacement;
            switch (m.group(1)) {
                case "port": replacement = String.valueOf(target.httpPort); break;
                case "debugPort": replacement = String.valueOf(target.debugPort); break;
                case "branch":
                    replacement = target.branch != null ? target.branch : String.valueOf(git(target.workDir).branch);
                    break;
                default: replacement = url(target);
            }
            m.appendReplacement(out, Matcher.quoteReplacement(replacement));
        }
        m.appendTail(out);
        return out.toString();
    }

    // ---- stopping -----------------------------------------------------------------------------------------------

    private void stopInstance(Instance inst) {
        ProcessHandle handle;
        Process build;
        synchronized (this) {
            if (!inst.state.active()) return;
            inst.generation++;
            inst.state = State.STOPPING;
            handle = inst.handle;
            build = inst.buildProcess;
            inst.save(home);
        }
        if (build != null) kill(build.toHandle());
        if (handle != null && handle.isAlive()) {
            Tomcat.shutdown(inst.shutdownPort, inst.shutdownKey);
            try {
                handle.onExit().get(15, TimeUnit.SECONDS);
            } catch (Exception e) {
                kill(handle);
            }
        }
        synchronized (this) {
            if (inst.state == State.STOPPING) {
                inst.state = State.STOPPED;
                inst.pid = 0;
                inst.handle = null;
                inst.buildProcess = null;
                inst.error = null;
                inst.save(home);
            }
        }
    }

    /** Ends a process this manager started, together with what it spawned (a build's Maven or Gradle JVM). */
    private static void kill(ProcessHandle handle) {
        handle.descendants().forEach(ProcessHandle::destroyForcibly);
        handle.destroyForcibly();
        try {
            handle.onExit().get(10, TimeUnit.SECONDS);
        } catch (Exception ignored) {
        }
    }

    // ---- lookup and reporting -----------------------------------------------------------------------------------

    /** An existing instance by server and branch, or directly by id ("orders@feature-x"). */
    private synchronized Instance find(String server, String branch) {
        if (server == null || server.isEmpty()) throw new ToolException("\"server\" is required");
        Instance byId = instances.get(server);
        if (byId != null && (branch == null || branch.isEmpty())) return byId;
        Config cfg = Config.load(home);
        ServerDef def = cfg.server(server.contains("@") ? server.substring(0, server.indexOf('@')) : server);
        if (branch != null && !branch.isEmpty()) {
            Instance onBranch = instances.get(def.name + "@" + Git.sanitize(branch));
            if (onBranch != null) return onBranch;
            Instance own = instances.get(def.name);
            if (own != null && branch.equals(own.branch == null ? git(def.repoPath()).branch : own.branch)) return own;
        }
        throw new ToolException("\"" + server + "\"" + (branch == null || branch.isEmpty() ? "" : " on branch \"" + branch + "\"")
            + " has not been started");
    }

    private synchronized Map<String, Object> describeLocked(Instance inst) {
        return describe(inst);
    }

    /** Call with the lock held. */
    private Map<String, Object> describe(Instance inst) {
        Map<String, Object> m = new LinkedHashMap<>();
        Git.Info info = inst.workDir != null && Files.isDirectory(inst.workDir) ? git(inst.workDir) : new Git.Info(null, null);
        m.put("id", inst.id);
        m.put("server", inst.server);
        String branch = inst.branch != null ? inst.branch : info.branch;
        if (branch != null) m.put("branch", branch);
        m.put("worktree", inst.branch != null);
        m.put("state", inst.state.name().toLowerCase(Locale.ROOT));
        boolean up = inst.state == State.STARTING || inst.state == State.RUNNING;
        if (up) m.put("url", url(inst));
        if (inst.httpPort > 0) m.put("port", inst.httpPort);
        if (up && inst.debug) m.put("debugPort", inst.debugPort);
        if (up && inst.pid > 0) m.put("pid", inst.pid);
        if (inst.state == State.RUNNING) {
            if (inst.httpStatus > 0) m.put("httpStatus", inst.httpStatus);
            if (inst.startedCommit != null) m.put("commit", inst.startedCommit);
            boolean stale = inst.startedCommit != null && info.commit != null
                && (!inst.startedCommit.equals(info.commit) || (inst.startedBranch != null && !inst.startedBranch.equals(info.branch)));
            m.put("stale", stale);
            if (stale) {
                m.put("staleReason", "started from " + inst.startedBranch + " " + inst.startedCommit + ", the folder is now at "
                    + info.branch + " " + info.commit + "; restart to pick it up");
            }
        }
        if (inst.error != null) m.put("error", inst.error);
        if (inst.workDir != null) m.put("folder", inst.workDir.toString());
        m.put("consoleLog", inst.consoleLog(home).toString());
        m.put("buildLog", inst.buildLog(home).toString());
        return m;
    }

    private Map<String, Object> describeUnstarted(ServerDef def) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", def.name);
        m.put("server", def.name);
        try {
            Path repo = def.repoPath();
            String branch = git(repo).branch;
            if (branch != null) m.put("branch", branch);
            m.put("folder", repo.toString());
        } catch (ToolException e) {
            m.put("error", e.getMessage());
        }
        m.put("worktree", false);
        m.put("state", "stopped");
        return m;
    }

    private static String url(Instance inst) {
        return "http://localhost:" + inst.httpPort + (inst.context == null ? "" : inst.context) + "/";
    }

    private Git.Info git(Path dir) {
        Git.Info cached = gitCache.get(dir);
        if (cached != null && System.currentTimeMillis() - cached.at < GIT_CACHE_MS) return cached;
        Git.Info fresh = Git.info(dir);
        gitCache.put(dir, fresh);
        return fresh;
    }

    private void await(List<Instance> list, int waitSeconds) {
        long deadline = System.currentTimeMillis() + Math.max(0, Math.min(waitSeconds, MAX_WAIT_SECONDS)) * 1000L;
        while (System.currentTimeMillis() < deadline) {
            boolean pending = false;
            synchronized (this) {
                for (Instance i : list) pending |= i.state == State.BUILDING || i.state == State.STARTING;
            }
            if (!pending) return;
            try {
                Thread.sleep(200);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    // ---- persistence and files ----------------------------------------------------------------------------------

    /** Picks up the instances of a previous daemon; Tomcats that are still alive stay under management. */
    private void restore() {
        Path dir = home.resolve("instances");
        if (!Files.isDirectory(dir)) return;
        try (DirectoryStream<Path> folders = Files.newDirectoryStream(dir)) {
            for (Path folder : folders) {
                Path file = folder.resolve("instance.json");
                if (!Files.isRegularFile(file)) continue;
                try {
                    Instance inst = Instance.read(file);
                    if (inst.id == null) continue;
                    ProcessHandle h = inst.pid > 0 ? ProcessHandle.of(inst.pid).orElse(null) : null;
                    boolean alive = h != null && h.isAlive() && startTime(h) == inst.pidStart;
                    if (alive && inst.state.active()) {
                        inst.state = State.RUNNING;
                        inst.handle = h;
                        long generation = inst.generation;
                        h.onExit().thenRun(() -> exited(inst, generation, "Tomcat exited"));
                    } else if (inst.state.active()) {
                        inst.state = State.STOPPED;
                        inst.pid = 0;
                    }
                    instances.put(inst.id, inst);
                    inst.save(home);
                } catch (IOException | RuntimeException ignored) {
                    // A damaged record is skipped; its folder stays for the user to inspect.
                }
            }
        } catch (IOException ignored) {
        }
    }

    private static long startTime(ProcessHandle h) {
        return h.info().startInstant().map(java.time.Instant::toEpochMilli).orElse(0L);
    }

    private static String tail(Path file, int lines) {
        if (!Files.isRegularFile(file)) return "";
        try (RandomAccessFile raf = new RandomAccessFile(file.toFile(), "r")) {
            long length = raf.length();
            int size = (int) Math.min(length, 512 * 1024);
            byte[] buf = new byte[size];
            raf.seek(length - size);
            raf.readFully(buf);
            String[] all = new String(buf, StandardCharsets.UTF_8).split("\r?\n");
            StringBuilder b = new StringBuilder();
            for (int k = Math.max(0, all.length - lines); k < all.length; k++) b.append(all[k]).append('\n');
            return b.toString();
        } catch (IOException e) {
            return "";
        }
    }

    private void deleteTree(Path dir) throws IOException {
        Path root = home.resolve("instances").toAbsolutePath().normalize();
        Path target = dir.toAbsolutePath().normalize();
        if (!target.startsWith(root) || target.equals(root)) throw new IOException("Refusing to delete " + target);
        if (!Files.exists(target)) return;
        try (Stream<Path> walk = Files.walk(target)) {
            for (Path p : (Iterable<Path>) walk.sorted(Comparator.reverseOrder())::iterator) Files.delete(p);
        }
    }
}
