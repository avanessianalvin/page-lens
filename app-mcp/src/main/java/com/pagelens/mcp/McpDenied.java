package com.pagelens.mcp;

/**
 * A tool call the owner's dashboard settings refuse (paused, tool switched off, hidden account, daily limit).
 * Claude gets the message as a tool error; mcp_call records {@code outcome}.
 */
class McpDenied extends RuntimeException {

    private final String outcome;

    McpDenied(String outcome, String message) {
        super(message, null, false, false);
        this.outcome = outcome;
    }

    String outcome() {
        return outcome;
    }
}
