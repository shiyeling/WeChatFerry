package com.wechat.ferry.control.command;

import lombok.Getter;

@Getter
public class ControlCommandException extends RuntimeException {

    private final String code;
    private final boolean retryable;

    public ControlCommandException(String code, String message, boolean retryable) {
        super(message);
        this.code = code;
        this.retryable = retryable;
    }
}
