package com.wechat.ferry.control.command;

public final class RobotControlCommandStatus {

    public static final String CREATED = "created";
    public static final String SENT = "sent";
    public static final String ACKED = "acked";
    public static final String RUNNING = "running";
    public static final String SUCCEEDED = "succeeded";
    public static final String FAILED = "failed";
    public static final String CANCELLED = "cancelled";
    public static final String EXPIRED = "expired";

    private RobotControlCommandStatus() {
    }
}
