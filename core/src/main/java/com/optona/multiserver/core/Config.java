package com.optona.multiserver.core;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/** servers.json, read again on every call so edits apply without restarting anything. */
public final class Config {
    static final Pattern NAME = Pattern.compile("[A-Za-z0-9._-]+");

    public final Path file;
    /** Short name to Tomcat folder. */
    public final Map<String, String> tomcats = new LinkedHashMap<>();
    public String tomcat;
    public String javaHome;
    public int maxInstances = 8;
    public int portBase = 8100;
    public int startTimeoutSeconds = 180;
    public final Map<String, ServerDef> servers = new LinkedHashMap<>();
    /** Profile name to (server name to branch; an empty branch means the repository as it is). */
    public final Map<String, Map<String, String>> profiles = new LinkedHashMap<>();

    private Config(Path file) {
        this.file = file;
    }

    public static Config load(Path home) {
        Path file = home.resolve(Home.CONFIG);
        Config c = new Config(file);
        if (!Files.isRegularFile(file)) return c;
        try {
            String text = new String(Files.readAllBytes(file), StandardCharsets.UTF_8);
            if (text.startsWith("﻿")) text = text.substring(1);
            c.read(Json.parseObject(text));
        } catch (IOException e) {
            throw new ToolException("Cannot read " + file + ": " + e.getMessage());
        } catch (IllegalArgumentException e) {
            throw new ToolException(file + ": " + e.getMessage());
        }
        return c;
    }

    public ServerDef server(String name) {
        ServerDef def = servers.get(name);
        if (def == null) {
            throw new ToolException("Unknown server \"" + name + "\". Configured servers: "
                + (servers.isEmpty() ? "none (edit " + file + ")" : String.join(", ", servers.keySet())));
        }
        return def;
    }

    private void read(Map<String, Object> root) {
        for (Map.Entry<String, Object> e : Json.map(root, "tomcats").entrySet()) {
            tomcats.put(e.getKey(), String.valueOf(e.getValue()));
        }
        tomcat = Json.str(root, "tomcat");
        javaHome = Json.str(root, "javaHome");
        maxInstances = Json.integer(root, "maxInstances", maxInstances);
        portBase = Json.integer(root, "portBase", portBase);
        startTimeoutSeconds = Json.integer(root, "startTimeoutSeconds", startTimeoutSeconds);
        if (portBase < 1024 || portBase > 60000) throw new IllegalArgumentException("\"portBase\" must be 1024-60000");

        for (Object o : Json.list(root, "servers")) {
            if (!(o instanceof Map)) throw new IllegalArgumentException("\"servers\" must hold objects");
            @SuppressWarnings("unchecked")
            ServerDef def = ServerDef.read((Map<String, Object>) o);
            if (servers.put(def.name, def) != null) {
                throw new IllegalArgumentException("Server \"" + def.name + "\" is defined twice");
            }
        }
        for (ServerDef def : servers.values()) {
            for (String d : def.dependsOn) {
                if (!servers.containsKey(d)) {
                    throw new IllegalArgumentException("Server \"" + def.name + "\" depends on unknown \"" + d + "\"");
                }
            }
        }
        Map<String, Object> allProfiles = Json.map(root, "profiles");
        for (String profile : allProfiles.keySet()) {
            Map<String, String> branches = new LinkedHashMap<>();
            for (Map.Entry<String, Object> b : Json.map(allProfiles, profile).entrySet()) {
                if (!servers.containsKey(b.getKey())) {
                    throw new IllegalArgumentException("Profile \"" + profile + "\" names unknown server \"" + b.getKey() + "\"");
                }
                branches.put(b.getKey(), b.getValue() == null ? "" : String.valueOf(b.getValue()));
            }
            profiles.put(profile, branches);
        }
    }

    /** One entry of "servers". */
    public static final class ServerDef {
        public String name;
        public String repo;
        public String build;
        public String artifact;
        public String context;
        public String tomcat;
        public String javaHome;
        public String serverXml;
        public int port;
        public int buildTimeoutMinutes = 20;
        public boolean debug = true;
        public final Map<String, String> env = new LinkedHashMap<>();
        public final List<String> jvmArgs = new ArrayList<>();
        public final List<String> dependsOn = new ArrayList<>();

        static ServerDef read(Map<String, Object> o) {
            ServerDef d = new ServerDef();
            d.name = Json.str(o, "name");
            if (d.name == null || !NAME.matcher(d.name).matches()) {
                throw new IllegalArgumentException("A server needs a \"name\" made of letters, digits, '.', '_' or '-'");
            }
            d.repo = required(o, "repo", d.name);
            d.artifact = required(o, "artifact", d.name);
            d.build = Json.str(o, "build");
            d.context = normalizeContext(Json.str(o, "context"), d.name);
            d.tomcat = Json.str(o, "tomcat");
            d.javaHome = Json.str(o, "javaHome");
            d.serverXml = Json.str(o, "serverXml");
            d.port = Json.integer(o, "port", 0);
            d.buildTimeoutMinutes = Json.integer(o, "buildTimeoutMinutes", d.buildTimeoutMinutes);
            d.debug = Json.bool(o, "debug", true);
            for (Map.Entry<String, Object> e : Json.map(o, "env").entrySet()) d.env.put(e.getKey(), String.valueOf(e.getValue()));
            for (Object a : Json.list(o, "jvmArgs")) d.jvmArgs.add(String.valueOf(a));
            for (Object a : Json.list(o, "dependsOn")) d.dependsOn.add(String.valueOf(a));
            return d;
        }

        private static String required(Map<String, Object> o, String key, String name) {
            String v = Json.str(o, key);
            if (v == null || v.trim().isEmpty()) {
                throw new IllegalArgumentException("Server \"" + name + "\" needs \"" + key + "\"");
            }
            return v.trim();
        }

        /** "" for the root context, otherwise "/name" without a trailing slash. */
        private static String normalizeContext(String context, String name) {
            String c = context == null ? "/" + name : context.trim();
            while (c.endsWith("/")) c = c.substring(0, c.length() - 1);
            if (!c.isEmpty() && !c.startsWith("/")) c = "/" + c;
            if (!c.matches("(/[A-Za-z0-9._~-]+)*")) {
                throw new IllegalArgumentException("Server \"" + name + "\" has an invalid \"context\": " + context);
            }
            return c;
        }

        public Path repoPath() {
            Path p = Paths.get(repo).toAbsolutePath().normalize();
            if (!Files.isDirectory(p)) throw new ToolException("Repository folder of \"" + name + "\" does not exist: " + p);
            return p;
        }

        public Path tomcatHome(Config cfg) {
            String t = tomcat != null ? tomcat : cfg.tomcat;
            if (t == null && cfg.tomcats.size() == 1) t = cfg.tomcats.keySet().iterator().next();
            if (t == null) {
                throw new ToolException("No Tomcat is set for \"" + name + "\". Add \"tomcats\": {\"default\": \"<folder>\"} to " + cfg.file);
            }
            Path home = Paths.get(cfg.tomcats.getOrDefault(t, t)).toAbsolutePath().normalize();
            if (!Files.isRegularFile(home.resolve("bin").resolve("bootstrap.jar"))) {
                throw new ToolException(home + " is not a Tomcat folder (bin/bootstrap.jar is missing)");
            }
            return home;
        }

        /** The JDK that runs Tomcat and the build: the server's, the file's, or the one running this process. */
        public Path javaHomePath(Config cfg) {
            String j = javaHome != null ? javaHome : cfg.javaHome;
            Path p = Paths.get(j != null ? j : System.getProperty("java.home")).toAbsolutePath().normalize();
            if (!Files.isRegularFile(p.resolve("bin").resolve(Home.windows() ? "java.exe" : "java"))) {
                throw new ToolException(p + " is not a Java home (bin/java is missing)");
            }
            return p;
        }
    }
}
