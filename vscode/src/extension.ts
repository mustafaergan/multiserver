import * as vscode from 'vscode';
import * as fs from 'fs';
import * as path from 'path';
import { randomBytes } from 'crypto';
import { CONFIG_TEMPLATE, Daemon, ToolError, WINDOWS, configFile, findJava, launcher } from './daemon';

const TITLE = 'Multi Server';

/** One row of the daemon's status: a server instance of a repository or of one of its branches. */
interface Row {
    id: string;
    server: string;
    branch?: string;
    worktree?: boolean;
    state: string;
    url?: string;
    debugPort?: number;
    error?: string;
    stale?: boolean;
    staleReason?: string;
    consoleLog?: string;
    buildLog?: string;
}

export function activate(context: vscode.ExtensionContext): void {
    let java: Promise<string> | undefined;
    const daemon = new Daemon(context.asAbsolutePath(path.join('server', 'multiserver-server.jar')), () => {
        if (!java) {
            const cfg = vscode.workspace.getConfiguration('java');
            const runtimes = cfg.get<{ path?: string; default?: boolean }[]>('configuration.runtimes') ?? [];
            java = findJava([
                vscode.workspace.getConfiguration('multiServer').get<string>('javaHome'),
                cfg.get<string>('jdt.ls.java.home'),
                ...[...runtimes].sort((a, b) => Number(!!b.default) - Number(!!a.default)).map(r => r.path),
                process.env.JAVA_HOME,
                process.env.JDK_HOME,
            ]);
            java.catch(() => { java = undefined; });
        }
        return java;
    });
    const view = new MultiServerView(context, daemon);

    context.subscriptions.push(
        { dispose: () => { view.dispose(); daemon.dispose(); } },
        vscode.window.registerWebviewViewProvider('multiServer.view', view,
            { webviewOptions: { retainContextWhenHidden: true } }),
        vscode.commands.registerCommand('multiServer.show', () =>
            vscode.commands.executeCommand('multiServer.view.focus')),
        vscode.commands.registerCommand('multiServer.editConfiguration', () => view.editConfiguration()),
        vscode.commands.registerCommand('multiServer.connectAgent', () => connectAgent(daemon)),
        vscode.workspace.onDidChangeConfiguration(e => {
            if (e.affectsConfiguration('multiServer.javaHome')) java = undefined;
        }),
    );
}

export function deactivate(): void {
    // subscriptions close the connection; the daemon and the servers keep running
}

function message(e: unknown): string {
    return e instanceof Error ? e.message : String(e);
}

/** Shows the command and the JSON that register Multi Server with an MCP client. */
async function connectAgent(daemon: Daemon): Promise<void> {
    try {
        await daemon.ensureInstalled();
    } catch {
        // The launcher is written again on the first connection; the text below is still correct.
    }
    const file = launcher();
    // A .cmd file cannot be started directly by most MCP clients on Windows, hence cmd /c.
    const claude = WINDOWS
        ? `claude mcp add multiserver -- cmd /c "${file}" mcp`
        : `claude mcp add multiserver -- "${file}" mcp`;
    const server = WINDOWS ? { command: 'cmd', args: ['/c', file, 'mcp'] } : { command: file, args: ['mcp'] };
    const json = JSON.stringify({ mcpServers: { multiserver: server } }, null, 2);
    const text = [
        '# Connect an AI Agent',
        '',
        'Multi Server is an MCP server that runs on this machine. Once registered, an agent can list your servers,',
        'start a repository or one of its branches, restart it after a change and read its log. It can run only what',
        '`servers.json` defines.',
        '',
        '## Claude Code',
        '',
        'Run once in a terminal:',
        '',
        '```',
        claude,
        '```',
        '',
        '## Cursor, Claude Desktop, Codex and other MCP clients',
        '',
        'Add a stdio server:',
        '',
        '```json',
        json,
        '```',
        '',
    ].join('\n');
    const document = await vscode.workspace.openTextDocument({ language: 'markdown', content: text });
    await vscode.window.showTextDocument(document, { preview: true });
    const copyClaude = 'Copy Claude Code Command';
    const copyJson = 'Copy JSON';
    const picked = await vscode.window.showInformationMessage(`${TITLE}: register the MCP server with your agent.`, copyClaude, copyJson);
    if (picked === copyClaude) await vscode.env.clipboard.writeText(claude);
    if (picked === copyJson) await vscode.env.clipboard.writeText(json);
}

/** The "Multi Server" panel: one row per server instance, refreshed from the daemon every two seconds while visible. */
class MultiServerView implements vscode.WebviewViewProvider {
    private view: vscode.WebviewView | undefined;
    private timer: NodeJS.Timeout | undefined;
    private refreshing = false;
    private config: string | undefined;

    constructor(private readonly context: vscode.ExtensionContext, private readonly daemon: Daemon) {}

    resolveWebviewView(view: vscode.WebviewView): void {
        this.view = view;
        const media = vscode.Uri.joinPath(this.context.extensionUri, 'media');
        view.webview.options = { enableScripts: true, localResourceRoots: [media] };
        view.webview.html = this.html(view.webview, media);
        view.webview.onDidReceiveMessage(m => this.receive(m).catch(e =>
            vscode.window.showErrorMessage(`${TITLE}: ${message(e)}`)));
        view.onDidChangeVisibility(() => { if (view.visible) this.refresh(); });
        view.onDidDispose(() => {
            this.view = undefined;
            this.dispose();
        });
        this.dispose();
        this.timer = setInterval(() => { if (this.view?.visible) this.refresh(); }, 2000);
    }

    dispose(): void {
        if (this.timer) clearInterval(this.timer);
        this.timer = undefined;
    }

    private async refresh(): Promise<void> {
        if (this.refreshing || !this.view) return;
        this.refreshing = true;
        try {
            const status = await this.daemon.call('status');
            this.config = status.configFile;
            this.view?.webview.postMessage({ type: 'rows', rows: status.servers ?? [], warning: status.configError ?? '' });
        } catch (e) {
            this.view?.webview.postMessage({ type: 'rows', rows: [], warning: `Multi Server is not reachable: ${message(e)}` });
        } finally {
            this.refreshing = false;
        }
    }

    /** Arguments naming a row: the server, plus the branch when it runs from a worktree. */
    private static target(row: Row): object {
        return { server: row.server, ...(row.worktree ? { branch: row.branch } : {}), waitSeconds: 0 };
    }

    private async run(tool: string, args: object = {}): Promise<void> {
        try {
            await this.daemon.call(tool, args);
        } catch (e) {
            if (e instanceof ToolError) vscode.window.showWarningMessage(`${TITLE}: ${e.message}`);
            else vscode.window.showErrorMessage(`${TITLE}: ${message(e)}`);
        }
        await this.refresh();
    }

    private async receive(m: any): Promise<void> {
        const row = m.row as Row | undefined;
        switch (m.type) {
            case 'ready':
                await this.refresh();
                break;
            case 'start':
                if (row) await this.run('start_server', MultiServerView.target(row));
                break;
            case 'restart':
                if (row) await this.run('restart_server', MultiServerView.target(row));
                break;
            case 'stop':
                if (row) await this.run('stop_server', MultiServerView.target(row));
                break;
            case 'startBranch': {
                if (!row) break;
                const branch = await vscode.window.showInputBox({
                    title: 'Start a Branch',
                    prompt: `Branch of ${row.server} to run next to the others`,
                });
                if (branch && branch.trim()) {
                    await this.run('start_server', { server: row.server, branch: branch.trim(), waitSeconds: 0 });
                }
                break;
            }
            case 'startAll':
                await this.run('start_all', { waitSeconds: 0 });
                break;
            case 'stopAll':
                await this.run('stop_all');
                break;
            case 'clean':
                await this.run('clean');
                break;
            case 'browse':
                if (row?.url) await vscode.env.openExternal(vscode.Uri.parse(row.url));
                break;
            case 'log':
                if (row) await this.showLog(row);
                break;
            case 'debug':
                if (row?.debugPort) await this.attachDebugger(row);
                break;
            case 'edit':
                await this.editConfiguration();
                break;
            case 'agent':
                await connectAgent(this.daemon);
                break;
        }
    }

    /** The console log, or the build log when the build failed or the server never got as far as a console. */
    private async showLog(row: Row): Promise<void> {
        const buildFailed = String(row.error ?? '').startsWith('Build');
        const consoleExists = !!row.consoleLog && fs.existsSync(row.consoleLog);
        const file = row.buildLog && (buildFailed || !consoleExists) ? row.buildLog : row.consoleLog;
        if (!file || !fs.existsSync(file)) {
            vscode.window.showWarningMessage(`${TITLE}: not found: ${file ?? 'log'}`);
            return;
        }
        await vscode.window.showTextDocument(vscode.Uri.file(file), { preview: true });
    }

    private async attachDebugger(row: Row): Promise<void> {
        try {
            const started = await vscode.debug.startDebugging(vscode.workspace.workspaceFolders?.[0], {
                type: 'java',
                name: `Multi Server: ${row.id}`,
                request: 'attach',
                hostName: '127.0.0.1',
                port: row.debugPort,
            });
            if (!started) throw new Error('the debug session did not start');
        } catch (e) {
            vscode.window.showErrorMessage(`${TITLE}: cannot attach the debugger to port ${row.debugPort} (${message(e)}). `
                + 'The "Debugger for Java" extension is needed.');
        }
    }

    async editConfiguration(): Promise<void> {
        try {
            const file = this.config ?? configFile();
            if (!fs.existsSync(file)) {
                fs.mkdirSync(path.dirname(file), { recursive: true });
                fs.writeFileSync(file, CONFIG_TEMPLATE);
            }
            await vscode.window.showTextDocument(vscode.Uri.file(file), { preview: false });
        } catch (e) {
            vscode.window.showErrorMessage(`${TITLE}: cannot open servers.json: ${message(e)}`);
        }
    }

    private html(webview: vscode.Webview, media: vscode.Uri): string {
        const nonce = randomBytes(16).toString('hex');
        const css = webview.asWebviewUri(vscode.Uri.joinPath(media, 'main.css'));
        const js = webview.asWebviewUri(vscode.Uri.joinPath(media, 'main.js'));
        return `<!DOCTYPE html>
<html lang="en">
<head>
<meta charset="UTF-8">
<meta http-equiv="Content-Security-Policy" content="default-src 'none'; style-src ${webview.cspSource}; script-src 'nonce-${nonce}';">
<meta name="viewport" content="width=device-width, initial-scale=1.0">
<link href="${css}" rel="stylesheet">
</head>
<body>
<div class="bar">
  <button data-row="start" title="Build and start the selected server">Start</button>
  <button data-row="startBranch" title="Run another branch of the selected server next to it, from a git worktree">Start a Branch…</button>
  <button data-row="restart" title="Stop, rebuild and start the selected server">Restart</button>
  <button data-row="stop" title="Stop the selected server">Stop</button>
  <span class="gap"></span>
  <button data-all="startAll" class="secondary" title="Start every configured server in dependency order">Start All</button>
  <button data-all="stopAll" class="secondary" title="Stop every running server">Stop All</button>
  <span class="gap"></span>
  <button data-row="browse" class="secondary" title="Open the server's URL">Open in Browser</button>
  <button data-row="log" class="secondary" title="Open the console log, or the build log when the build failed">Show Log</button>
  <button data-row="debug" class="secondary" title="Attach the debugger to the selected server">Attach Debugger</button>
  <span class="gap"></span>
  <button data-all="edit" class="secondary" title="Open the list of servers, Tomcats and profiles">Edit servers.json</button>
  <button data-all="agent" class="secondary" title="Show how to add Multi Server to Claude Code, Cursor and other MCP clients">Connect an AI Agent</button>
  <button data-all="clean" class="secondary" title="Delete the folders and git worktrees of stopped servers">Clean Up</button>
</div>
<div class="table">
  <table>
    <thead><tr><th class="s">Server</th><th class="b">Branch</th><th class="t">State</th><th class="u">URL</th><th class="d">Debug Port</th><th>Note</th></tr></thead>
    <tbody id="rows"></tbody>
  </table>
  <div id="empty" class="empty" hidden>No servers yet. <a href="#" id="emptyEdit">Edit servers.json</a></div>
</div>
<div id="warning" class="warning" hidden></div>
<script nonce="${nonce}" src="${js}"></script>
</body>
</html>`;
    }
}
