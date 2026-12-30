package com.wechat.ferry.control.protocol;

import lombok.Getter;

@Getter
public class ControlProtocolException extends RuntimeException {

    private final String code;
    private final boolean retryable;
    private final int closeCode;

    public ControlProtocolException(String code, String message, boolean retryable, int closeCode) {
        super(message);
        this.code = code;
        this.retryable = retryable;
        this.closeCode = closeCode;
    }
}
