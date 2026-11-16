package com.vernu.sms.core;

/** How a phone callback (sms-status, receive-sms) treats the server's HTTP answer. Contract: spec/auth.md#revocation. */
public final class CallbackRetry {
    private CallbackRetry() {}

    /** 401 and 403 mean the device key is missing, revoked or not this device's: no retry can succeed. */
    public static boolean isFinal(int httpStatus) {
        return httpStatus == 401 || httpStatus == 403;
    }
}
