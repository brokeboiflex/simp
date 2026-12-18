package com.anytech.simp.core;

/** How the phone reaches a host with or without the control socket. Contract: spec/core/transport.md, "Hosts without a socket". */
public final class ControlChannel {
    private ControlChannel() {}

    /** A socketless host is pulled this often, besides on every FCM wake. */
    public static final long PULL_INTERVAL_MS = 5 * 60_000L;
    /** A socketless host is offered the socket again this often. */
    public static final long SOCKET_RETRY_MS = 60 * 60_000L;
    /** A successful HTTP control exchange keeps the phone online for this long. */
    public static final long HTTP_ONLINE_MS = 10 * 60_000L;
    /** A live control socket loses its grants after this long without ready/heartbeat confirmation. */
    public static final long SOCKET_GRANT_TIMEOUT_MS = 75_000L;

    /** Maximum age of the last successful control confirmation before locally cached grants expire. */
    public static long grantTimeoutMs(boolean socketless) {
        return socketless ? HTTP_ONLINE_MS : SOCKET_GRANT_TIMEOUT_MS;
    }

    /**
     * Whether the HTTP answer to the socket upgrade means the host serves no socket. Not reaching the host,
     * a 5xx, 408 and 429 do not: they keep the ordinary reconnect loop.
     */
    public static boolean refusesSocket(int httpStatus) {
        return httpStatus >= 400 && httpStatus < 500 && httpStatus != 408 && httpStatus != 429;
    }

    /**
     * Whether the phone shows itself online: its socket is open, or its latest HTTP control exchange
     * succeeded at most {@link #HTTP_ONLINE_MS} ago. Timestamps are epoch milliseconds, 0 for never.
     */
    public static boolean online(boolean socketOpen, long lastHttpSuccess, long lastHttpFailure, long now) {
        if (socketOpen) return true;
        return lastHttpSuccess > 0 && lastHttpSuccess >= lastHttpFailure && now - lastHttpSuccess <= HTTP_ONLINE_MS;
    }

    /** Exponential WebSocket reconnect delay in seconds: 1, 2, 4, 8, 16, capped at 30. */
    public static long reconnectDelaySeconds(int failures) {
        int clamped = Math.max(0, Math.min(5, failures));
        return Math.min(30L, 1L << clamped);
    }
}
