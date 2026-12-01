package com.optona.multiserver.core;

/** A problem the caller can act on (bad name, missing artifact, failed build); its message is shown as is. */
public final class ToolException extends RuntimeException {
    public ToolException(String message) {
        super(message);
    }
}
