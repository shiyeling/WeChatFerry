package com.wechat.ferry.service;

import com.wechat.ferry.control.command.ControlCommandException;
import com.wechat.ferry.control.command.RobotControlCommandService;
import com.wechat.ferry.control.command.RobotControlCommandStatus;
import com.wechat.ferry.control.command.RobotControlCommandView;
import com.wechat.ferry.control.connection.RobotControlConnection;
import com.wechat.ferry.control.file.FileTransferResult;
import com.wechat.ferry.control.file.RobotControlFile;
import com.wechat.ferry.control.file.RobotControlFileService;
import com.wechat.ferry.entity.vo.request.WxPpWcfPatOnePatMsgReq;
import com.wechat.ferry.entity.vo.request.WxPpWcfSendEmojiMsgReq;
import com.wechat.ferry.entity.vo.request.WxPpWcfSendFileMsgReq;
import com.wechat.ferry.entity.vo.request.WxPpWcfSendImageMsgReq;
import com.wechat.ferry.entity.vo.request.WxPpWcfSendRichTextMsgReq;
import com.wechat.ferry.entity.vo.request.WxPpWcfSendTextMsgReq;
import com.wechat.ferry.entity.vo.request.WxPpWcfSendXmlMsgReq;
import com.wechat.ferry.entity.vo.response.WxPpWcfContactsResp;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 上行业务接口的内部下行路由器：有 v1 WebSocket 连接时优先使用类型化命令，
 * 没有 v1 连接时由 Controller 回退旧 NNG。
 */
@Service
@Slf4j
public class RobotWebSocketOperationFacade {

    public static final String V1_FILE_SCHEME = "v1-file://";

    private static final long STATUS_QUERY_TIMEOUT_MS = 15_000L;
    private static final long CONTACT_QUERY_TIMEOUT_MS = 25_000L;
    private static final long SEND_MESSAGE_TIMEOUT_MS = 35_000L;
    private static final Set<String> IMAGE_EXTENSIONS = Collections.unmodifiableSet(
        new LinkedHashSet<>(Arrays.asList(".jpg", ".jpeg", ".png", ".gif", ".bmp", ".webp")));

    private final RobotControlCommandService commandService;
    private final RobotControlFileService fileService;
    private final HttpClient httpClient = HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(5))
        .followRedirects(HttpClient.Redirect.NORMAL)
        .build();

    public RobotWebSocketOperationFacade(RobotControlCommandService commandService,
                                         RobotControlFileService fileService) {
        this.commandService = commandService;
        this.fileService = fileService;
    }

    public List<WxPpWcfContactsResp> queryContacts(RobotControlConnection connection) {
        List<WxPpWcfContactsResp> result = new ArrayList<>();
        for (Map<String, Object> item : listAllItems(
            connection, "LIST_CONTACTS", Collections.singletonMap("includeAvatars", true))) {
            WxPpWcfContactsResp response = new WxPpWcfContactsResp();
            response.setWeChatUid(stringValue(item, "wxid"));
            response.setWeChatNo(stringValue(item, "wechatId"));
            response.setWeChatNickname(stringValue(item, "nickname"));
            response.setWeChatRemark(stringValue(item, "remark"));
            response.setHeadImgUrl(stringValue(item, "avatarUrl"));
            result.add(response);
        }
        if (connection.getCommandTypes().contains("LIST_GROUPS")) {
            for (Map<String, Object> item : listAllItems(
                connection, "LIST_GROUPS", Collections.singletonMap("includeAvatars", true))) {
                WxPpWcfContactsResp response = new WxPpWcfContactsResp();
                response.setWeChatUid(stringValue(item, "wxid"));
                response.setWeChatNickname(StringUtils.defaultIfBlank(
                    stringValue(item, "name"), stringValue(item, "nickname")));
                response.setWeChatRemark(stringValue(item, "remark"));
                response.setHeadImgUrl(stringValue(item, "avatarUrl"));
                result.add(response);
            }
        }
        return result;
    }

    public void sendText(RobotControlConnection connection, WxPpWcfSendTextMsgReq request) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("receiverWxid", request.getRecipient());
        payload.put("text", request.getMsgText());
        List<String> mentioned = new ArrayList<>();
        if (Boolean.TRUE.equals(request.getIsAtAll())) {
            mentioned.add("notify@all");
        } else if (request.getAtUsers() != null) {
            mentioned.addAll(request.getAtUsers());
        }
        payload.put("mentionedWxids", mentioned);
        requireSuccess(connection, "SEND_TEXT", payload, SEND_MESSAGE_TIMEOUT_MS);
    }

    public void sendImage(RobotControlConnection connection, WxPpWcfSendImageMsgReq request) {
        String fileId = resolveClientFileId(connection, request.getResourcePath(), true);
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("receiverWxid", request.getRecipient());
        payload.put("fileId", fileId);
        requireSuccess(connection, "SEND_IMAGE", payload, SEND_MESSAGE_TIMEOUT_MS);
    }

    public void sendFile(RobotControlConnection connection, WxPpWcfSendFileMsgReq request) {
        String fileId = resolveClientFileId(connection, request.getResourcePath(), false);
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("receiverWxid", request.getRecipient());
        payload.put("fileId", fileId);
        requireSuccess(connection, "SEND_FILE", payload, SEND_MESSAGE_TIMEOUT_MS);
    }

    public void sendXml(RobotControlConnection connection, WxPpWcfSendXmlMsgReq request) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("receiverWxid", request.getRecipient());
        payload.put("xmlContent", request.getXmlContent());
        payload.put("xmlType", parseXmlType(request.getXmlType()));
        if (StringUtils.isNotBlank(request.getResourcePath())) {
            payload.put("coverFileId", resolveClientFileId(connection, request.getResourcePath(), false));
        }
        requireSuccess(connection, "SEND_XML", payload, SEND_MESSAGE_TIMEOUT_MS);
    }

    public void sendEmotion(RobotControlConnection connection, WxPpWcfSendEmojiMsgReq request) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("receiverWxid", request.getRecipient());
        payload.put("fileId", resolveClientFileId(connection, request.getResourcePath(), false));
        requireSuccess(connection, "SEND_EMOTION", payload, SEND_MESSAGE_TIMEOUT_MS);
    }

    public void sendRichText(RobotControlConnection connection, WxPpWcfSendRichTextMsgReq request) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("receiverWxid", request.getRecipient());
        payload.put("name", StringUtils.defaultString(request.getName()));
        payload.put("account", StringUtils.defaultString(request.getAccount()));
        payload.put("title", StringUtils.defaultString(request.getTitle()));
        payload.put("digest", StringUtils.defaultString(request.getDigest()));
        payload.put("jumpUrl", StringUtils.defaultString(request.getJumpUrl()));
        payload.put("thumbnailUrl", StringUtils.defaultString(request.getThumbnailUrl()));
        requireSuccess(connection, "SEND_RICH_TEXT", payload, SEND_MESSAGE_TIMEOUT_MS);
    }

    public void sendPat(RobotControlConnection connection, WxPpWcfPatOnePatMsgReq request) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("roomId", request.getRecipient());
        payload.put("targetWxid", request.getPatUser());
        requireSuccess(connection, "SEND_PAT", payload, SEND_MESSAGE_TIMEOUT_MS);
    }

    public void clickLogin(RobotControlConnection connection) {
        requireSuccess(connection, "WECHAT_CLICK_LOGIN", Collections.emptyMap(), SEND_MESSAGE_TIMEOUT_MS);
    }

    /**
     * 下发 GET_LOGIN_QR，并校验客户端通过 LOGIN_QR 文件用途回传的结果。
     */
    public LoginQrCapture captureLoginQr(RobotControlConnection connection) {
        RobotControlCommandView command = requireSuccessCommand(
            connection, "GET_LOGIN_QR", Collections.emptyMap(), SEND_MESSAGE_TIMEOUT_MS
        );
        String fileId = stringValue(command.getResultData(), "fileId");
        if (StringUtils.isBlank(fileId)) {
            throw new ControlCommandException("LOGIN_QR_UNAVAILABLE", "客户端未返回登录窗口图片标识", true);
        }
        RobotControlFile file = validateLoginQrFile(connection, fileId, command.getCommandId());
        return new LoginQrCapture(
            file.getFileId(), file.getFileName(), file.getMimeType(), file.getSizeBytes(),
            file.getExpiresAt() == null ? "" : file.getExpiresAt().toString()
        );
    }

    public RobotControlFileService.DownloadedFile loadLoginQrFile(RobotControlConnection connection, String fileId) {
        RobotControlFileService.DownloadedFile downloaded = fileService.loadFile(fileId);
        validateLoginQrMetadata(connection, downloaded.getMetadata(), null);
        return downloaded;
    }

    public String uploadFile(RobotControlConnection connection, MultipartFile multipartFile) throws IOException {
        String fileName = multipartFile.getOriginalFilename();
        String mimeType = StringUtils.defaultIfBlank(multipartFile.getContentType(), "application/octet-stream");
        FileTransferResult result = fileService.sendFileToClient(
            connection.getClientId(), fileName, mimeType, multipartFile.getBytes(), null
        );
        log.info("Uploaded file through v1 WebSocket: clientId={}, fileId={}, fileName={}, size={}",
            connection.getClientId(), result.getFileId(), result.getFileName(), result.getSizeBytes());
        return V1_FILE_SCHEME + result.getFileId();
    }

    private String resolveClientFileId(RobotControlConnection connection, String resourcePath, boolean imageOnly) {
        if (StringUtils.isBlank(resourcePath)) {
            throw new ControlCommandException("INVALID_ARGUMENT", "资源路径不能为空", false);
        }
        String resource = resourcePath.trim();
        if (resource.startsWith(V1_FILE_SCHEME)) {
            String fileId = resource.substring(V1_FILE_SCHEME.length());
            if (StringUtils.isBlank(fileId)) {
                throw new ControlCommandException("INVALID_FILE", "fileId 不能为空", false);
            }
            return fileId;
        }

        ResourceData resourceData = readResource(resource);
        validateImageExtension(resourceData.fileName, imageOnly);
        FileTransferResult uploaded = fileService.sendFileToClient(
            connection.getClientId(),
            resourceData.fileName,
            resourceData.mimeType,
            resourceData.data,
            null
        );
        return uploaded.getFileId();
    }

    private ResourceData readResource(String resource) {
        try {
            URI uri = URI.create(resource);
            if ("http".equalsIgnoreCase(uri.getScheme()) || "https".equalsIgnoreCase(uri.getScheme())) {
                HttpRequest request = HttpRequest.newBuilder(uri)
                    .timeout(Duration.ofSeconds(15))
                    .GET()
                    .build();
                HttpResponse<byte[]> response = httpClient.send(request, HttpResponse.BodyHandlers.ofByteArray());
                if (response.statusCode() < 200 || response.statusCode() >= 300) {
                    throw new ControlCommandException("INVALID_FILE",
                        "下载资源失败，HTTP 状态码：" + response.statusCode(), true);
                }
                String path = uri.getPath();
                String fileName = StringUtils.defaultIfBlank(
                    path == null ? null : Paths.get(path).getFileName().toString(), "resource");
                String mimeType = response.headers().firstValue("Content-Type").orElse("application/octet-stream");
                return new ResourceData(fileName, mimeType, response.body());
            }
        } catch (IllegalArgumentException ignored) {
            // 非 URI 时按本机文件路径处理。
        } catch (IOException e) {
            throw new ControlCommandException("INVALID_FILE", "读取资源失败：" + e.getMessage(), true);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new ControlCommandException("INVALID_FILE", "下载资源被中断", true);
        }

        try {
            Path path = Paths.get(resource).toAbsolutePath().normalize();
            if (!Files.isRegularFile(path)) {
                throw new ControlCommandException("INVALID_FILE",
                    "文件不存在或无法从主控服务访问，请先通过 HTTP 上传接口上传", false);
            }
            String mimeType = Files.probeContentType(path);
            return new ResourceData(
                path.getFileName().toString(),
                StringUtils.defaultIfBlank(mimeType, mediaTypeFromExtension(path.getFileName().toString())),
                Files.readAllBytes(path)
            );
        } catch (ControlCommandException e) {
            throw e;
        } catch (Exception e) {
            throw new ControlCommandException("INVALID_FILE", "读取资源失败：" + e.getMessage(), false);
        }
    }

    private void validateImageExtension(String fileName, boolean imageOnly) {
        if (imageOnly && !IMAGE_EXTENSIONS.contains(extensionOf(fileName))) {
            throw new ControlCommandException("UNSUPPORTED_FILE_TYPE",
                "SEND_IMAGE 只允许发送图片文件", false);
        }
    }

    private List<Map<String, Object>> listAllItems(RobotControlConnection connection, String commandType,
                                                   Map<String, Object> extraPayload) {
        List<Map<String, Object>> result = new ArrayList<>();
        long offset = 0;
        long limit = 500;
        while (true) {
            Map<String, Object> payload = new LinkedHashMap<>(extraPayload);
            payload.put("offset", offset);
            payload.put("limit", limit);
            Map<String, Object> data = requireSuccess(
                connection, commandType, payload, CONTACT_QUERY_TIMEOUT_MS
            );
            List<Map<String, Object>> page = mapList(data.get("items"));
            result.addAll(page);
            long nextOffset = longValue(data.get("nextOffset"), offset + page.size());
            long total = longValue(data.get("total"), result.size());
            if (page.isEmpty() || nextOffset >= total || nextOffset <= offset) {
                return result;
            }
            offset = nextOffset;
        }
    }

    private Map<String, Object> requireSuccess(RobotControlConnection connection, String commandType,
                                               Map<String, Object> payload, long timeoutMs) {
        RobotControlCommandView command = requireSuccessCommand(connection, commandType, payload, timeoutMs);
        return command.getResultData() == null ? new LinkedHashMap<>() : command.getResultData();
    }

    private RobotControlCommandView requireSuccessCommand(RobotControlConnection connection, String commandType,
                                                          Map<String, Object> payload, long timeoutMs) {
        RobotControlCommandView command = commandService.executeAndWait(
            connection.getClientId(), commandType, payload, null, timeoutMs
        );
        if (!RobotControlCommandStatus.SUCCEEDED.equals(command.getStatus())) {
            throw new ControlCommandException(
                StringUtils.defaultIfBlank(command.getResultCode(), "WCF_OPERATION_FAILED"),
                StringUtils.defaultIfBlank(command.getResultMessage(), "客户端执行命令失败"),
                false
            );
        }
        return command;
    }

    private RobotControlFile validateLoginQrFile(RobotControlConnection connection, String fileId,
                                                 String commandId) {
        RobotControlFile file = fileService.loadFile(fileId).getMetadata();
        validateLoginQrMetadata(connection, file, commandId);
        return file;
    }

    private void validateLoginQrMetadata(RobotControlConnection connection, RobotControlFile file,
                                         String expectedCommandId) {
        if (file == null
            || !StringUtils.equals(connection.getClientId(), file.getClientId())
            || !"LOGIN_QR".equals(file.getPurpose())
            || !"image/png".equalsIgnoreCase(file.getMimeType())
            || (expectedCommandId != null
                && !StringUtils.equals(expectedCommandId, file.getRelatedCommandId()))) {
            throw new ControlCommandException("LOGIN_QR_UNAVAILABLE", "登录窗口图片与当前登录命令不匹配", false);
        }
    }

    private long parseXmlType(String value) {
        if (StringUtils.isBlank(value)) {
            throw new ControlCommandException("INVALID_ARGUMENT", "xmlType 不能为空", false);
        }
        try {
            long parsed = Long.parseLong(value.trim());
            if (parsed < 0 || parsed > 9_007_199_254_740_991L) {
                throw new NumberFormatException("out of range");
            }
            return parsed;
        } catch (NumberFormatException e) {
            throw new ControlCommandException("INVALID_ARGUMENT", "xmlType 必须是非负安全整数", false);
        }
    }

    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> mapList(Object value) {
        if (!(value instanceof List)) {
            return Collections.emptyList();
        }
        List<Map<String, Object>> result = new ArrayList<>();
        for (Object item : (List<?>) value) {
            if (item instanceof Map) {
                result.add((Map<String, Object>) item);
            }
        }
        return result;
    }

    private String stringValue(Map<String, Object> map, String key) {
        Object value = map == null ? null : map.get(key);
        return value instanceof String ? (String) value : "";
    }

    private long longValue(Object value, long defaultValue) {
        return value instanceof Number ? ((Number) value).longValue() : defaultValue;
    }

    private String extensionOf(String fileName) {
        int index = fileName.lastIndexOf('.');
        return index < 0 ? "" : fileName.substring(index).toLowerCase(Locale.ROOT);
    }

    private String mediaTypeFromExtension(String fileName) {
        String extension = extensionOf(fileName);
        if (".jpg".equals(extension) || ".jpeg".equals(extension)) return "image/jpeg";
        if (".png".equals(extension)) return "image/png";
        if (".gif".equals(extension)) return "image/gif";
        if (".bmp".equals(extension)) return "image/bmp";
        if (".webp".equals(extension)) return "image/webp";
        if (".pdf".equals(extension)) return "application/pdf";
        if (".txt".equals(extension)) return "text/plain";
        return "application/octet-stream";
    }

    private static final class ResourceData {
        private final String fileName;
        private final String mimeType;
        private final byte[] data;

        private ResourceData(String fileName, String mimeType, byte[] data) {
            this.fileName = fileName;
            this.mimeType = mimeType;
            this.data = data;
        }
    }

    public static final class LoginQrCapture {
        private final String fileId;
        private final String fileName;
        private final String mimeType;
        private final long sizeBytes;
        private final String expiresAt;

        public LoginQrCapture(String fileId, String fileName, String mimeType, long sizeBytes, String expiresAt) {
            this.fileId = fileId;
            this.fileName = fileName;
            this.mimeType = mimeType;
            this.sizeBytes = sizeBytes;
            this.expiresAt = expiresAt;
        }

        public String getFileId() {
            return fileId;
        }

        public String getFileName() {
            return fileName;
        }

        public String getMimeType() {
            return mimeType;
        }

        public long getSizeBytes() {
            return sizeBytes;
        }

        public String getExpiresAt() {
            return expiresAt;
        }
    }
}
