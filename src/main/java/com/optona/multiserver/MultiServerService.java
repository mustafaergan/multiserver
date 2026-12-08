package com.optona.multiserver;

import com.intellij.openapi.Disposable;
import com.intellij.openapi.application.ApplicationManager;
import com.intellij.openapi.application.PathManager;
import com.intellij.openapi.components.Service;
import com.optona.multiserver.core.Client;
import com.optona.multiserver.core.Home;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Map;

/**
 * The IDE's connection to the Multi Server daemon. The daemon is a separate process so the servers keep running
 * when the IDE closes and so AI agents reach the same instances through the MCP bridge.
 */
@Service(Service.Level.APP)
public final class MultiServerService implements Disposable {
    private final Object installLock = new Object();
    private Client client;
    private boolean installed;

    public static MultiServerService getInstance() {
        return ApplicationManager.getApplication().getService(MultiServerService.class);
    }

    /** Calls a daemon tool; must not be used on the UI thread. Reconnects once when the daemon has gone away. */
    public synchronized Map<String, Object> call(String tool, Map<String, Object> arguments) throws IOException {
        IOException last = null;
        for (int attempt = 0; attempt < 2; attempt++) {
            try {
                if (client == null) client = Client.connect(Home.dir(), install());
                return client.call(tool, arguments);
            } catch (IOException e) {
                last = e;
                dispose();
            }
        }
        throw last;
    }

    /**
     * Copies the server jar out of the plugin folder and writes a launcher next to it. The daemon must not run
     * from the plugin folder: on Windows it would lock the jar and block the next plugin update. The launcher gives
     * AI agents a command that stays the same when the IDE or the plugin moves.
     */
    public Path install() throws IOException {
        // A lock of its own: call() holds the service's lock for as long as a tool runs, and the Connect an AI Agent
        // dialog calls this on the UI thread.
        synchronized (installLock) {
            return installLocked();
        }
    }

    private Path installLocked() throws IOException {
        Path bin = Home.dir().resolve("bin");
        Path jar = bin.resolve("multiserver-server.jar");
        if (installed) return jar;
        String source = PathManager.getJarPathForClass(Client.class);
        if (source == null) throw new IOException("Cannot locate multiserver-server.jar in the plugin");
        Path sourceJar = Paths.get(source);
        Files.createDirectories(bin);
        try {
            if (!Files.isRegularFile(jar) || Files.size(jar) != Files.size(sourceJar)
                || Files.getLastModifiedTime(jar).compareTo(Files.getLastModifiedTime(sourceJar)) < 0) {
                Files.copy(sourceJar, jar, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException e) {
            // A running daemon holds the old copy; it is used until that daemon ends.
            if (!Files.isRegularFile(jar)) throw e;
        }
        writeLauncher(jar);
        installed = true;
        return jar;
    }

    public static Path launcher() {
        return Home.dir().resolve(Home.windows() ? "multiserver.cmd" : "multiserver");
    }

    private static void writeLauncher(Path jar) throws IOException {
        String java = Paths.get(System.getProperty("java.home"), "bin", Home.windows() ? "java.exe" : "java").toString();
        Path launcher = launcher();
        if (Home.windows()) {
            boolean ascii = (java + jar).chars().allMatch(c -> c < 128);
            String text = "@echo off\r\n" + (ascii ? "" : "chcp 65001 >nul\r\n")
                + "\"" + java + "\" -jar \"" + jar + "\" %*\r\n";
            Files.write(launcher, text.getBytes(StandardCharsets.UTF_8));
        } else {
            Files.write(launcher, ("#!/bin/sh\nexec \"" + java + "\" -jar \"" + jar + "\" \"$@\"\n").getBytes(StandardCharsets.UTF_8));
            try {
                Files.setPosixFilePermissions(launcher, PosixFilePermissions.fromString("rwxr-xr-x"));
            } catch (UnsupportedOperationException ignored) {
            }
        }
    }

    @Override
    public synchronized void dispose() {
        if (client != null) client.close();
        client = null;
    }
}
