package com.wechat.ferry.control.protocol;

import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.Set;

public final class ControlProtocolConstants {

    public static final String ENDPOINT = "/wechat-ferry/control/v1";
    public static final String SUBPROTOCOL = "wxrobot.control.v1";
    public static final String CLIENT_TYPE = "wx-robot-client";

    public static final Set<String> KNOWN_CAPABILITIES = Collections.unmodifiableSet(
        new LinkedHashSet<>(Arrays.asList(
            "wechat.start",
            "wechat.stop",
            "wechat.status",
            "wechat.account",
            "wechat.contacts",
            "wechat.groups",
            "message.text",
            "message.image",
            "message.file",
            "message.xml",
            "message.emotion",
            "message.richtext",
            "message.pat",
            "wechat.login.status",
            "wechat.login.qr",
            "wechat.login.auto",
            "screen.capture",
            "file.transfer"
        ))
    );

    private ControlProtocolConstants() {
    }
}
