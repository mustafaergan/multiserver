import * as fs from 'fs';
import * as net from 'net';
import * as os from 'os';
import * as path from 'path';
import { execFile, spawn } from 'child_process';

export const WINDOWS = process.platform === 'win32';
const SERVER_JAR = 'multiserver-server.jar';
const MAIN = 'com.optona.multiserver.core.Main';

/** A tool answered with an error of its own (unknown server, build failed): a message for the user, not a crash. */
export class ToolError extends Error {}

/** MULTISERVER_HOME, then ~/.mydebug-multiserver: configuration, instance folders and the daemon's connection file. */
export function home(): string {
    const p = process.env.MULTISERVER_HOME;
    return p ? path.resolve(p) : path.join(os.homedir(), '.mydebug-multiserver');
}

export function launcher(): string {
    return path.join(home(), WINDOWS ? 'multiserver.cmd' : 'multiserver');
}

export function configFile(): string {
    return path.join(home(), 'servers.json');
}

/** A template for a first servers.json; the example entry is meant to be replaced. */
export const CONFIG_TEMPLATE = `{
  "tomcats": { "default": "C:/tools/apache-tomcat-10.1.34" },
  "servers": [
    {
      "name": "example",
      "repo": "C:/dev/example",
      "build": "mvn -q -DskipTests package",
      "artifact": "target/example.war",
      "context": "/example"
    }
  ],
  "profiles": {}
}
`;

function javaVersion(java: string): Promise<number> {
    return new Promise(resolve => {
        execFile(java, ['-version'], { timeout: 15000, windowsHide: true }, (error, stdout, stderr) => {
            const m = /version "(\d+)(?:\.(\d+))?/.exec(String(stderr) + String(stdout));
            if (error || !m) resolve(0);
            else resolve(m[1] === '1' ? Number(m[2] ?? 0) : Number(m[1]));
        });
    });
}

/** The first Java 17+ among the given homes, then "java" on the PATH. */
export async function findJava(homes: (string | undefined)[]): Promise<string> {
    const exe = WINDOWS ? 'java.exe' : 'java';
    const candidates: string[] = [];
    for (const h of homes) {
        if (!h) continue;
        const java = path.join(h, 'bin', exe);
        if (fs.existsSync(java) && !candidates.includes(java)) candidates.push(java);
    }
    candidates.push('java');
    for (const java of candidates) {
        if (await javaVersion(java) >= 17) return java;
    }
    throw new Error('Multi Server needs Java 17 or newer to run its daemon. Set "multiServer.javaHome".');
}

/**
 * Copies the server jar out of the extension folder and writes a launcher next to it. The daemon must not run from
 * the extension folder: on Windows it would lock the jar and block the next update. The launcher gives AI agents a
 * command that stays the same when the extension moves.
 */
export function install(extensionJar: string, java: string): string {
    const bin = path.join(home(), 'bin');
    const jar = path.join(bin, SERVER_JAR);
    fs.mkdirSync(bin, { recursive: true });
    try {
        const source = fs.statSync(extensionJar);
        const target = fs.existsSync(jar) ? fs.statSync(jar) : undefined;
        if (!target || target.size !== source.size || target.mtimeMs < source.mtimeMs) fs.copyFileSync(extensionJar, jar);
    } catch (e) {
        // A running daemon holds the old copy; it is used until that daemon ends.
        if (!fs.existsSync(jar)) throw e;
    }
    if (WINDOWS) {
        const ascii = /^[\x00-\x7f]*$/.test(java + jar);
        fs.writeFileSync(launcher(), `@echo off\r\n${ascii ? '' : 'chcp 65001 >nul\r\n'}"${java}" -jar "${jar}" %*\r\n`);
    } else {
        fs.writeFileSync(launcher(), `#!/bin/sh\nexec "${java}" -jar "${jar}" "$@"\n`, { mode: 0o755 });
    }
    return jar;
}

interface Pending {
    resolve: (value: any) => void;
    reject: (error: Error) => void;
}

/** A connection to the daemon: the token as the first line, then one JSON-RPC message per line. */
class Connection {
    private readonly pending = new Map<number, Pending>();
    private nextId = 1;
    private buffer = '';
    closed = false;

    constructor(private readonly socket: net.Socket) {
        socket.setEncoding('utf8');
        socket.on('data', (chunk: string) => {
            this.buffer += chunk;
            let end: number;
            while ((end = this.buffer.indexOf('\n')) >= 0) {
                const line = this.buffer.substring(0, end);
                this.buffer = this.buffer.substring(end + 1);
                if (!line.trim()) continue;
                try {
                    const response = JSON.parse(line);
                    const p = this.pending.get(response.id);
                    if (!p) continue;
                    this.pending.delete(response.id);
                    if (response.error) p.reject(new Error(String(response.error.message ?? 'error')));
                    else p.resolve(response.result ?? {});
                } catch {
                    // not a JSON line: ignore
                }
            }
        });
        const gone = () => {
            this.closed = true;
            for (const p of this.pending.values()) p.reject(new Error('The daemon closed the connection'));
            this.pending.clear();
        };
        socket.on('close', gone);
        socket.on('error', gone);
    }

    request(method: string, params: object, timeoutMs = 0): Promise<any> {
        return new Promise((resolve, reject) => {
            if (this.closed) {
                reject(new Error('The daemon closed the connection'));
                return;
            }
            const id = this.nextId++;
            let timer: NodeJS.Timeout | undefined;
            this.pending.set(id, {
                resolve: v => { if (timer) clearTimeout(timer); resolve(v); },
                reject: e => { if (timer) clearTimeout(timer); reject(e); },
            });
            if (timeoutMs > 0) {
                timer = setTimeout(() => {
                    this.pending.delete(id);
                    reject(new Error('The daemon did not answer'));
                }, timeoutMs);
            }
            this.socket.write(JSON.stringify({ jsonrpc: '2.0', id, method, params }) + '\n', 'utf8');
        });
    }

    close(): void {
        this.socket.destroy();
    }
}

function tryConnect(): Promise<Connection | undefined> {
    return new Promise(resolve => {
        let info: { port?: number; token?: string };
        try {
            info = JSON.parse(fs.readFileSync(path.join(home(), 'daemon.json'), 'utf8'));
        } catch {
            resolve(undefined);
            return;
        }
        const port = Number(info?.port);
        if (!Number.isInteger(port) || port <= 0 || port > 65535) {
            // A damaged daemon.json: treat it like no daemon, so a new one is started.
            resolve(undefined);
            return;
        }
        const socket = net.connect({ host: '127.0.0.1', port });
        socket.once('error', () => resolve(undefined));
        socket.once('connect', async () => {
            const connection = new Connection(socket);
            socket.write(String(info.token) + '\n', 'utf8');
            try {
                // A ping proves the token was accepted: the daemon closes the connection otherwise.
                await connection.request('ping', {}, 5000);
                resolve(connection);
            } catch {
                connection.close();
                resolve(undefined);
            }
        });
    });
}

/** The editor's connection to the Multi Server daemon; starts the daemon first when none is running. */
export class Daemon {
    private connection: Connection | undefined;
    private connecting: Promise<Connection> | undefined;

    constructor(private readonly extensionJar: string, private readonly java: () => Promise<string>) {}

    private async connect(): Promise<Connection> {
        let c = await tryConnect();
        if (c) return c;
        const java = await this.java();
        const jar = install(this.extensionJar, java);
        fs.mkdirSync(home(), { recursive: true });
        const log = fs.openSync(path.join(home(), 'daemon.log'), 'a');
        const child = spawn(java, [`-Dmultiserver.home=${home()}`, '-cp', jar, MAIN, 'daemon'],
            { detached: true, stdio: ['ignore', log, log], windowsHide: true });
        child.on('error', () => { /* reported below as "did not start" */ });
        child.unref();
        fs.closeSync(log);
        const deadline = Date.now() + 20000;
        while (Date.now() < deadline) {
            c = await tryConnect();
            if (c) return c;
            await new Promise(resolve => setTimeout(resolve, 200));
        }
        throw new Error(`The MyDebug Multi Server daemon did not start; see ${path.join(home(), 'daemon.log')}`);
    }

    private async ready(): Promise<Connection> {
        if (this.connection && !this.connection.closed) return this.connection;
        if (!this.connecting) {
            this.connecting = this.connect().finally(() => { this.connecting = undefined; });
        }
        this.connection = await this.connecting;
        return this.connection;
    }

    /** Calls a daemon tool and returns its JSON result. Reconnects once when the daemon has gone away. */
    async call(tool: string, args: object = {}): Promise<any> {
        let last: unknown;
        for (let attempt = 0; attempt < 2; attempt++) {
            try {
                const connection = await this.ready();
                const result = await connection.request('tools/call', { name: tool, arguments: args });
                const text = String(result.content?.[0]?.text ?? '');
                if (result.isError) throw new ToolError(text);
                return text ? JSON.parse(text) : {};
            } catch (e) {
                if (e instanceof ToolError) throw e;
                last = e;
                this.dispose();
            }
        }
        throw last instanceof Error ? last : new Error(String(last));
    }

    /** Makes sure the jar and the launcher are in the home folder; returns the launcher's path. */
    async ensureInstalled(): Promise<string> {
        install(this.extensionJar, await this.java());
        return launcher();
    }

    dispose(): void {
        this.connection?.close();
        this.connection = undefined;
    }
}
