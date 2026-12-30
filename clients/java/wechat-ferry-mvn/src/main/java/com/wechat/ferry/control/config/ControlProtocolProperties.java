package com.wechat.ferry.control.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import java.io.File;

/**
 * 微信助手 v1 控制协议运行参数。
 */
@Data
@Component
@ConfigurationProperties(prefix = "wechat.ferry.control")
public class ControlProtocolProperties {

    private String serverVersion = "2.0.0";
    private long authTimeoutMs = 5_000L;
    private long registerTimeoutMs = 5_000L;
    private long heartbeatIntervalMs = 20_000L;
    private long heartbeatTimeoutMs = 60_000L;
    private long statusIntervalMs = 30_000L;
    private long commandAckTimeoutMs = 2_000L;
    private long commandStartWindowMs = 10_000L;
    private long commandMaxLifetimeMs = 60_000L;
    private int commandMaxSendAttempts = 5;
    private long commandResultRetryMs = 5_000L;
    private int commandResultMaxSendAttempts = 5;
    private long commandResultDeliveryTimeoutMs = 60_000L;
    private long commandRetentionMs = 86_400_000L;
    private int maxControlMessageBytes = 262_144;
    private int maxChunkSizeBytes = 1_048_576;
    private long maxFileSizeBytes = 104_857_600L;
    private long fileIdTtlMs = 1_800_000L;
    private long loginQrFileTtlMs = 120_000L;
    private long maxLoginQrFileBytes = 10_485_760L;
    private int maxTransfersPerConnection = 4;
    private long transferResumeTtlMs = 300_000L;
    private long fileTransferTimeoutMs = 30_000L;
    private long fileAckTimeoutMs = 2_000L;
    private String fileStorageDir = System.getProperty("java.io.tmpdir")
        + File.separator + "wechat-ferry-control-files";
}
