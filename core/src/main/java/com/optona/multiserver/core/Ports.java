package com.optona.multiserver.core;

import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.util.Set;

/** Finds ports nobody listens on. */
final class Ports {
    private Ports() {
    }

    static boolean free(int port) {
        // Both binds are tried: on Windows a loopback bind can succeed while another process holds the wildcard.
        try (ServerSocket any = new ServerSocket(port)) {
            any.setReuseAddress(false);
        } catch (IOException e) {
            return false;
        }
        try (ServerSocket loopback = new ServerSocket(port, 1, InetAddress.getLoopbackAddress())) {
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    /** First free port at or above {@code from} that no other instance has reserved. */
    static int allocate(int from, Set<Integer> reserved) {
        for (int p = from; p < 65000; p++) {
            if (!reserved.contains(p) && free(p)) return p;
        }
        throw new ToolException("No free port found from " + from);
    }
}
