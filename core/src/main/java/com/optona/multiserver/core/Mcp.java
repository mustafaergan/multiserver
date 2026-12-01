package com.optona.multiserver.core;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The Model Context Protocol side: one JSON-RPC message in, at most one out. The same messages serve AI agents
 * (through the stdio bridge) and the IDE plugins, so there is a single code path to the manager.
 */
public final class Mcp {
    private static final List<String> PROTOCOLS = List.of("2025-06-18", "2025-03-26", "2024-11-05");

    private final Manager manager;
    private final Runnable shutdown;

    public Mcp(Manager manager, Runnable shutdown) {
        this.manager = manager;
        this.shutdown = shutdown;
    }

    public static String version() {
        String v = Mcp.class.getPackage().getImplementationVersion();
        return v == null ? "dev" : v;
    }

    /** Returns the response line, or null for notifications. */
    public String handle(String line) {
        Map<String, Object> request;
        try {
            request = Json.parseObject(line);
        } catch (RuntimeException e) {
            return error(null, -32700, "Parse error: " + e.getMessage());
        }
        Object id = request.get("id");
        String method = Json.str(request, "method");
        if (method == null) return null;
        if (id == null) return null;
        try {
            Map<String, Object> params = Json.map(request, "params");
            switch (method) {
                case "initialize": {
                    String asked = Json.str(params, "protocolVersion");
                    return result(id, Json.obj(
                        "protocolVersion", PROTOCOLS.contains(asked) ? asked : PROTOCOLS.get(0),
                        "capabilities", Json.obj("tools", new LinkedHashMap<String, Object>()),
                        "serverInfo", Json.obj("name", "mydebug-multi-server", "title", "MyDebug Multi Server AI", "version", version()),
                        "instructions", INSTRUCTIONS));
                }
                case "ping":
                    return result(id, new LinkedHashMap<String, Object>());
                case "tools/list":
                    return result(id, Json.obj("tools", tools()));
                case "tools/call":
                    return result(id, call(Json.str(params, "name"), Json.map(params, "arguments")));
                case "daemon/shutdown":
                    if (Json.bool(params, "stopServers", false)) manager.stopAll();
                    shutdown.run();
                    return result(id, new LinkedHashMap<String, Object>());
                default:
                    return error(id, -32601, "Method not found: " + method);
            }
        } catch (RuntimeException e) {
            return error(id, -32603, String.valueOf(e.getMessage()));
        }
    }

    private Map<String, Object> call(String name, Map<String, Object> a) {
        try {
            Object out;
            String server = Json.str(a, "server");
            String branch = Json.str(a, "branch");
            int wait = Json.integer(a, "waitSeconds", 60);
            switch (name == null ? "" : name) {
                case "status": out = manager.status(); break;
                case "start_server": out = manager.start(required(server, "server"), branch, wait); break;
                case "stop_server": out = manager.stop(required(server, "server"), branch); break;
                case "restart_server": out = manager.restart(required(server, "server"), branch, wait); break;
                case "tail_log":
                    out = manager.tailLog(required(server, "server"), branch, Json.integer(a, "lines", 80), Json.str(a, "log"));
                    break;
                case "start_profile": out = manager.startProfile(required(Json.str(a, "profile"), "profile"), wait); break;
                case "start_all": out = manager.startAll(wait); break;
                case "stop_all": out = manager.stopAll(); break;
                case "clean": out = manager.clean(); break;
                default: throw new ToolException("Unknown tool: " + name);
            }
            return content(Json.pretty(out), false);
        } catch (ToolException | IllegalArgumentException e) {
            return content(e.getMessage(), true);
        } catch (RuntimeException e) {
            return content(e.toString(), true);
        }
    }

    private static String required(String value, String name) {
        if (value == null || value.isEmpty()) throw new ToolException("\"" + name + "\" is required");
        return value;
    }

    private static Map<String, Object> content(String text, boolean isError) {
        List<Object> content = new ArrayList<>();
        content.add(Json.obj("type", "text", "text", text));
        return Json.obj("content", content, "isError", isError);
    }

    private static String result(Object id, Object result) {
        return Json.write(Json.obj("jsonrpc", "2.0", "id", id, "result", result));
    }

    private static String error(Object id, int code, String message) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("jsonrpc", "2.0");
        m.put("id", id);
        m.put("error", Json.obj("code", code, "message", message));
        return Json.write(m);
    }

    // ---- tool catalogue -----------------------------------------------------------------------------------------

    private static final String INSTRUCTIONS =
        "Runs the user's web applications on local Tomcat servers, one instance per repository and branch, each on its "
        + "own port. Call status first: it lists the configured servers, their branches, URLs and states. "
        + "start_server with a branch other than the checked-out one builds and runs that branch from a separate git "
        + "worktree, leaving the user's working folder untouched. After changing code, call restart_server and read "
        + "tail_log if the state is failed. Servers and their build commands come from the user's servers.json; they "
        + "cannot be defined through these tools.";

    private static final String SERVER = "Server name from status, or an instance id such as \"orders@feature-x\".";
    private static final String BRANCH = "Git branch. Omit to use the repository folder as it is checked out.";
    private static final String WAIT = "Seconds to wait for the result before returning the current state (default 60, max 300).";

    private static List<Object> tools() {
        List<Object> t = new ArrayList<>();
        t.add(tool("status", "List every configured server and running instance: branch, state "
            + "(stopped, building, starting, running, stopping, failed), URL, ports, and whether the running code is stale "
            + "because the folder moved to another commit or branch.", true));
        t.add(tool("start_server", "Build a server's repository and start it on its own Tomcat and port. With a branch that is "
            + "not checked out, the branch is built in a separate git worktree and runs side by side with the others. Returns "
            + "the URL once it answers.", false, "server", SERVER, "branch", BRANCH, "waitSeconds|integer", WAIT));
        t.add(tool("stop_server", "Stop one instance.", false, "server", SERVER, "branch", BRANCH));
        t.add(tool("restart_server", "Stop, rebuild and start an instance again; use it after code changes.", false,
            "server", SERVER, "branch", BRANCH, "waitSeconds|integer", WAIT));
        t.add(tool("tail_log", "Last lines of an instance's Tomcat console output or of its build output.", true,
            "server", SERVER, "branch", BRANCH, "lines|integer", "How many lines (default 80, max 1000).",
            "log", "\"console\" (default) or \"build\"."));
        t.add(tool("start_profile", "Start a named set of servers, each on the branch the profile gives, in dependency order.",
            false, "profile", "Profile name from status.", "waitSeconds|integer", WAIT));
        t.add(tool("start_all", "Start every configured server from its repository folder, in dependency order.", false,
            "waitSeconds|integer", WAIT));
        t.add(tool("stop_all", "Stop every running instance.", false));
        t.add(tool("clean", "Delete the folders of stopped instances and remove their git worktrees. A worktree with "
            + "uncommitted changes is kept and reported.", false));
        return t;
    }

    /** {@code properties}: name (optionally "name|type"), description, ... ; "server" and "profile" are required. */
    private static Map<String, Object> tool(String name, String description, boolean readOnly, String... properties) {
        Map<String, Object> props = new LinkedHashMap<>();
        List<Object> required = new ArrayList<>();
        for (int k = 0; k + 1 < properties.length; k += 2) {
            String[] nameAndType = properties[k].split("\\|");
            props.put(nameAndType[0], Json.obj("type", nameAndType.length > 1 ? nameAndType[1] : "string", "description", properties[k + 1]));
            if (nameAndType[0].equals("server") || nameAndType[0].equals("profile")) required.add(nameAndType[0]);
        }
        Map<String, Object> schema = new LinkedHashMap<>();
        schema.put("type", "object");
        schema.put("properties", props);
        if (!required.isEmpty()) schema.put("required", required);
        return Json.obj("name", name, "description", description, "inputSchema", schema,
            "annotations", Json.obj("readOnlyHint", readOnly));
    }
}
