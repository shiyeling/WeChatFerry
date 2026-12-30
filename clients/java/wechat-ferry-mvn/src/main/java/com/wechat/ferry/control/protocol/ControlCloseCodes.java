package com.wechat.ferry.control.protocol;

/**
 * v1 协议约定的应用层 WebSocket 关闭码。
 */
public final class ControlCloseCodes {

    public static final int NORMAL = 1000;
    public static final int GOING_AWAY = 1001;
    public static final int INVALID_FRAME_PAYLOAD = 1007;
    public static final int MESSAGE_TOO_BIG = 1009;
    public static final int PROTOCOL_ERROR = 4400;
    public static final int AUTH_FAILED = 4401;
    public static final int FORBIDDEN = 4403;
    public static final int CONNECTION_REPLACED = 4409;
    public static final int RATE_LIMITED = 4429;
    public static final int INTERNAL_ERROR = 4500;

    private ControlCloseCodes() {
    }
}
