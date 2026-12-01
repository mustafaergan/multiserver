# MyDebug Multi Server AI

Run several Tomcat servers side by side, one per repository and one more per git branch when you need it, and let
your AI coding agent start, restart and inspect them through MCP.

- **Many repositories, one list** – describe your web applications once in `servers.json`. Each gets its own Tomcat
  instance (a private `CATALINA_BASE`) and its own free port. Nothing is written into the Tomcat installation.
- **Branches side by side** – start another branch of the same repository and it is built in a separate git worktree
  and served on another port. Your working folder is never switched.
- **Stale marker** – an instance started from an older commit or another branch is flagged until it is restarted.
- **Profiles** – name a combination ("orders on `feature-pay`, billing on `main`") and start it in dependency order.
- **MCP server** – Claude Code, Cursor, Codex and other agents get `status`, `start_server`, `stop_server`,
  `restart_server`, `tail_log`, `start_profile`, `start_all`, `stop_all` and `clean`.
- **IntelliJ IDEA tool window** – the same list with start, stop, restart, open in browser, show log and attach
  debugger.
- **VS Code panel** – the same list as an extension, in [`vscode/`](vscode/README.md); both editors talk to the same
  daemon.

## How it fits together

```
AI agent ──stdio──▶ multiserver mcp ─┐
IntelliJ / VS Code panel ────────────┼─▶ daemon (one per user, loopback + token) ─▶ Tomcat, Tomcat, Tomcat …
command line ────────────────────────┘
```

The daemon is a separate small Java process, so servers keep running when the IDE closes and every client sees the
same instances. It starts on demand and exits after ten idle minutes; Tomcats that are still running are picked up
again by the next daemon. Everything lives in `~/.mydebug-multiserver` (override with `MULTISERVER_HOME`).

## servers.json

`~/.mydebug-multiserver/servers.json`, read again on every call:

```json
{
  "tomcats": { "10": "C:/tools/apache-tomcat-10.1.34", "9": "C:/tools/apache-tomcat-9.0.98" },
  "tomcat": "10",
  "servers": [
    {
      "name": "orders",
      "repo": "C:/dev/orders",
      "build": "mvn -q -DskipTests package",
      "artifact": "target/orders.war",
      "context": "/orders",
      "dependsOn": ["billing"],
      "env": { "BILLING_URL": "${url:billing}" },
      "jvmArgs": ["-Xmx512m"]
    },
    {
      "name": "billing",
      "repo": "C:/dev/billing",
      "build": "gradlew.bat war",
      "artifact": "build/exploded",
      "tomcat": "9",
      "javaHome": "C:/jdks/jdk-8"
    }
  ],
  "profiles": { "payment": { "orders": "feature-pay", "billing": "" } }
}
```

| Key | Meaning |
|---|---|
| `repo` | Repository folder. |
| `build` | Command run in the repository (or the branch's worktree) before every start. Optional. |
| `artifact` | WAR file or exploded folder, relative to the repository. |
| `context` | Context path; defaults to `/<name>`, `"/"` for the root. |
| `tomcat`, `javaHome` | Per server, or once at the top level. A name from `tomcats` or a folder. |
| `port` | Fixed HTTP port for the repository instance; branch instances always get a free one from `portBase` (8100). |
| `env`, `jvmArgs` | May use `${port}`, `${url}`, `${branch}`, `${debugPort}` and `${port:other}`, `${url:other}`. |
| `dependsOn` | Servers started and answering first when several are started together. |
| `debug` | `false` to start without a debug port. |
| `serverXml` | Your own `server.xml` template in the repository; must use `${http.port}`, `${shutdown.port}`, `${shutdown.key}`. |
| `maxInstances`, `startTimeoutSeconds` | Top level; 8 and 180 by default. |

The application's own `META-INF/context.xml` is kept. Each instance gets its own session cookie name
(`JSESSIONID_<port>`), because browsers share cookies between the ports of `localhost`.

## AI agents

In the tool window press **Connect an AI Agent**, or register the launcher the plugin writes:

```
claude mcp add multiserver -- cmd /c "%USERPROFILE%\.mydebug-multiserver\multiserver.cmd" mcp
```

On macOS and Linux the launcher is `~/.mydebug-multiserver/multiserver`. An agent can start and stop only what
`servers.json` defines; build commands cannot be passed through the tools, branch names are validated, and servers
listen on `127.0.0.1` only.

## Command line

```
multiserver status | start-all | stop-all | clean
multiserver start|stop|restart|log SERVER [BRANCH]
multiserver profile NAME
multiserver shutdown [--stop-servers]
```

## Limits in 0.1.0

Tomcat only. Instances share whatever your applications share (database, files, scheduled jobs); give each profile its
own through `env`. `clean` keeps a worktree that has uncommitted changes. A daemon started by an older plugin version
keeps running until it is idle or `multiserver shutdown` is called.

## Build

```
.\gradlew.bat buildPlugin        # build/distributions/multiserver-<version>.zip
.\gradlew.bat :core:e2e          # downloads a Tomcat and runs two repositories and a branch end to end
.\gradlew.bat runIde
```

| Folder | What |
|---|---|
| `core/` | Daemon, MCP server, stdio bridge and command line: `multiserver-server.jar`, Java 17+, no dependencies |
| `src/` | The IntelliJ IDEA plugin: tool window and the connection to the daemon |

## License

Apache-2.0.
