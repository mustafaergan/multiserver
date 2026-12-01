package com.optona.multiserver.core;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Entry point of multiserver-server.jar.
 * <pre>
 *   mcp                         MCP server on stdin/stdout, for AI agents (starts the daemon when needed)
 *   daemon                      the background process itself
 *   status | start-all | stop-all | clean
 *   start|stop|restart|log SERVER [BRANCH]
 *   profile NAME
 *   shutdown [--stop-servers]   end the daemon
 * </pre>
 */
public final class Main {
    private Main() {
    }

    public static void main(String[] args) throws Exception {
        Path home = Home.dir();
        String command = args.length == 0 ? "help" : args[0];
        switch (command) {
            case "daemon":
                Daemon.run(home);
                return;
            case "mcp":
                bridge(home);
                return;
            case "help":
            case "--help":
            case "-h":
                System.out.println("MyDebug Multi Server AI " + Mcp.version() + "\n"
                    + "  mcp                                  MCP server on stdio for AI agents\n"
                    + "  status | start-all | stop-all | clean\n"
                    + "  start|stop|restart|log SERVER [BRANCH]\n"
                    + "  profile NAME\n"
                    + "  shutdown [--stop-servers]            end the background process\n"
                    + "Configuration: " + home.resolve(Home.CONFIG));
                return;
            default:
                System.exit(cli(home, command, args));
        }
    }

    private static int cli(Path home, String command, String[] args) throws IOException {
        Map<String, Object> a = new LinkedHashMap<>();
        if (args.length > 1) a.put(command.equals("profile") ? "profile" : "server", args[1]);
        if (args.length > 2) a.put("branch", args[2]);
        a.put("waitSeconds", 300);
        String tool;
        switch (command) {
            case "status": tool = "status"; break;
            case "start": tool = "start_server"; break;
            case "stop": tool = "stop_server"; break;
            case "restart": tool = "restart_server"; break;
            case "log": tool = "tail_log"; break;
            case "profile": tool = "start_profile"; break;
            case "start-all": tool = "start_all"; break;
            case "stop-all": tool = "stop_all"; break;
            case "clean": tool = "clean"; break;
            case "shutdown":
                try (Client c = Client.connect(home, null)) {
                    c.request("daemon/shutdown", Json.obj("stopServers", args.length > 1 && args[1].equals("--stop-servers")));
                }
                return 0;
            default:
                System.err.println("Unknown command: " + command + " (try help)");
                return 2;
        }
        try (Client c = Client.connect(home, null)) {
            Map<String, Object> result = c.call(tool, a);
            System.out.println(tool.equals("tail_log") ? Json.str(result, "text") : Json.pretty(result));
            return 0;
        } catch (ToolException e) {
            System.err.println(e.getMessage());
            return 1;
        }
    }

    /** MCP over stdio is newline-delimited JSON-RPC, which is what the daemon speaks; the bridge only copies bytes. */
    private static void bridge(Path home) throws IOException {
        Client c = Client.connect(home, null);
        InputStream stdin = System.in;
        OutputStream stdout = System.out;
        Thread up = new Thread(() -> {
            try {
                copy(stdin, c.rawOut());
            } catch (IOException ignored) {
            }
            // The agent closed its side.
            Runtime.getRuntime().halt(0);
        }, "multiserver-bridge-up");
        up.setDaemon(true);
        up.start();
        try {
            copy(c.rawIn(), stdout);
        } catch (IOException ignored) {
        }
        Runtime.getRuntime().halt(0);
    }

    private static void copy(InputStream in, OutputStream out) throws IOException {
        byte[] buf = new byte[8192];
        int n;
        while ((n = in.read(buf)) > 0) {
            out.write(buf, 0, n);
            out.flush();
        }
    }
}
