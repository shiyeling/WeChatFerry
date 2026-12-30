package com.wechat.ferry.control.file;

import lombok.AllArgsConstructor;
import lombok.Data;

@Data
@AllArgsConstructor
public class FileTransferResult {

    private String transferId;
    private String fileId;
    private String fileName;
    private String mimeType;
    private long sizeBytes;
    private String sha256;
    private String expiresAt;
}
