package com.wechat.ferry.control.file;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;
import org.springframework.data.annotation.Id;
import org.springframework.data.mongodb.core.mapping.Document;

import java.time.Instant;

/**
 * v1 文件协议完成后保存在服务端的文件索引。
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@Document(collection = "robot_control_files")
public class RobotControlFile {

    @Id
    private String fileId;

    private String clientId;
    private String transferId;
    private String purpose;
    private String relatedCommandId;
    private String fileName;
    private String mimeType;
    private long sizeBytes;
    private String sha256;
    private String storageFileName;
    private Instant expiresAt;
    private Instant createdAt;
}
