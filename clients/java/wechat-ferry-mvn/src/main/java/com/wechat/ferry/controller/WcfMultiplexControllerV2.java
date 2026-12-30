package com.wechat.ferry.controller;

import com.wechat.ferry.entity.TResponse;
import com.wechat.ferry.entity.vo.request.*;
import com.wechat.ferry.entity.vo.response.*;
import com.wechat.ferry.enums.ResponseCodeEnum;
import com.wechat.ferry.control.connection.RobotControlConnection;
import com.wechat.ferry.control.connection.RobotControlConnectionRegistry;
import com.wechat.ferry.control.command.ControlCommandException;
import com.wechat.ferry.control.file.RobotControlFileService;
import com.wechat.ferry.controller.ws.dto.RobotStatus;
import com.wechat.ferry.service.RobotTokenService;
import com.wechat.ferry.service.RobotWebSocketOperationFacade;
import com.wechat.ferry.service.WeChatDllService;
import com.wechat.ferry.service.impl.WcfServiceMultiplexerV2;
import io.swagger.annotations.Api;
import io.swagger.annotations.ApiOperation;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.io.FileSystemResource;
import org.springframework.core.io.Resource;
import org.springframework.http.CacheControl;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.util.StringUtils;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.util.UriUtils;

import javax.servlet.http.HttpServletRequest;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * 控制层-Java封装的微信机器人的HTTP API接口
 *
 * @author shiyeling@gmail.com
 * @date 2024-10-01 15:48
 */
@Slf4j
@RestController
@RequestMapping("/wechat-ferry/{token}")
@Api(tags = "微信消息处理-接口")
//@CrossOrigin(originPatterns = "*", allowedHeaders = "*", allowCredentials = "true")

@CrossOrigin(
    origins = {"http://localhost:5173", "http://127.0.0.1:5173"},      // MUST be explicit when using credentials
    allowedHeaders = "*",
    allowCredentials = "true",
    methods = {RequestMethod.GET, RequestMethod.POST, RequestMethod.OPTIONS}
)

public class WcfMultiplexControllerV2 {

    @Autowired
    private WcfServiceMultiplexerV2 serviceMultiplexer;

    @Autowired
    private RobotTokenService robotTokenService;

    @Autowired
    private RobotControlConnectionRegistry controlConnectionRegistry;

    @Autowired
    private RobotWebSocketOperationFacade webSocketOperationFacade;

    @ApiOperation(value = "查询机器人运行状态", notes = "botStatus")
    @PostMapping(value = "/botStatus")
    public TResponse<Boolean> botRunningStatus(@PathVariable String token) {
        try {
            boolean online = controlConnectionRegistry.getActiveReadyConnectionByToken(token) != null
                || serviceMultiplexer.isBotOnline(token);
            return TResponse.ok(ResponseCodeEnum.SUCCESS, online);
        } catch (Exception e) {
            log.error("查询登录状态出错：{}", e.getMessage(), e);
            return TResponse.fail(e.getMessage());
        }
    }

    @ApiOperation(value = "查询登录状态", notes = "loginStatus")
    @PostMapping(value = "/loginStatus")
    public TResponse<Boolean> loginStatus(@PathVariable String token) {
        try {
            RobotControlConnection controlConnection =
                controlConnectionRegistry.getActiveReadyConnectionByToken(token);
            if (controlConnection != null) {
                RobotStatus status = controlConnection.getRobotStatus();
                return TResponse.ok(ResponseCodeEnum.SUCCESS, status != null && status.isLoggedIn());
            }
            WeChatDllService weChatDllService = serviceMultiplexer.getService(token);
            if (weChatDllService != null) {
                Boolean status = weChatDllService.loginStatus();
                return TResponse.ok(ResponseCodeEnum.SUCCESS, status);
            } else {
                return TResponse.fail("机器人不在线");
            }
        } catch (Exception e) {
            log.error("查询登录状态出错：{}", e.getMessage(), e);
            return TResponse.fail(e.getMessage());
        }
    }

    @ApiOperation(value = "获取登录微信内部识别号UID", notes = "queryLoginWeChatUid")
    @PostMapping(value = "/loginWeChatUid")
    public TResponse<String> queryLoginWeChatUid(@PathVariable String token) {
        RobotControlConnection controlConnection =
            controlConnectionRegistry.getActiveReadyConnectionByToken(token);
        if (controlConnection != null && controlConnection.getRobotStatus() != null) {
            return TResponse.ok(ResponseCodeEnum.SUCCESS,
                controlConnection.getRobotStatus().getWeChatUid());
        }
        WeChatDllService weChatDllService = serviceMultiplexer.getService(token);
        String weChatUid = weChatDllService.queryLoginWeChatUid();
        return TResponse.ok(ResponseCodeEnum.SUCCESS, weChatUid);
    }


    @ApiOperation(value = "获取登录二维码", notes = "queryLoginQrCode")
    @PostMapping(value = "/loginQrCode")
    public TResponse<WxPpWcfQrCodeResp> queryLoginQrCode(@PathVariable String token) {
        RobotControlConnection controlConnection =
            controlConnectionRegistry.getActiveReadyConnectionByToken(token);
        if (controlConnection != null) {
            RobotStatus status = controlConnection.getRobotStatus();
            if (status != null && status.isLoggedIn()) {
                return TResponse.ok(ResponseCodeEnum.SUCCESS,
                    new WxPpWcfQrCodeResp("", "已登录"));
            }
            if (status != null && "quickLoginAvailable".equals(status.getLoginMode())) {
                return TResponse.ok(ResponseCodeEnum.SUCCESS,
                    new WxPpWcfQrCodeResp("", "需手动登录或使用一键登录"));
            }
            try {
                RobotWebSocketOperationFacade.LoginQrCapture capture =
                    webSocketOperationFacade.captureLoginQr(controlConnection);
                WxPpWcfQrCodeResp response = new WxPpWcfQrCodeResp(
                    loginQrDownloadUrl(token, capture.getFileId()), ""
                );
                response.setFileId(capture.getFileId());
                response.setMimeType(capture.getMimeType());
                response.setExpiresAt(capture.getExpiresAt());
                return TResponse.ok(ResponseCodeEnum.SUCCESS, response);
            } catch (Exception e) {
                log.warn("Capturing v1 login window image failed: {}", e.getMessage());
                return TResponse.fail(e.getMessage());
            }
        }
        WeChatDllService weChatDllService = serviceMultiplexer.getService(token);
        WxPpWcfQrCodeResp weChatUid = weChatDllService.queryLoginQrCode();
        return TResponse.ok(ResponseCodeEnum.SUCCESS, weChatUid);
    }

    @ApiOperation(value = "读取登录窗口或二维码图片", notes = "由 loginQrCode 返回的短期地址")
    @GetMapping(value = "/loginQrCode/{fileId}")
    public ResponseEntity<Resource> downloadLoginQrCode(@PathVariable String token,
                                                         @PathVariable String fileId) {
        RobotControlConnection controlConnection =
            controlConnectionRegistry.getActiveReadyConnectionByToken(token);
        if (controlConnection == null) {
            throw new ControlCommandException("CLIENT_BUSY", "机器人不在线或尚未完成 v1 注册", true);
        }
        RobotControlFileService.DownloadedFile downloaded =
            webSocketOperationFacade.loadLoginQrFile(controlConnection, fileId);
        MediaType mediaType;
        try {
            mediaType = MediaType.parseMediaType(downloaded.getMetadata().getMimeType());
        } catch (Exception e) {
            mediaType = MediaType.IMAGE_PNG;
        }
        ContentDisposition disposition = ContentDisposition.inline()
            .filename(downloaded.getMetadata().getFileName(), StandardCharsets.UTF_8)
            .build();
        return ResponseEntity.ok()
            .contentType(mediaType)
            .contentLength(downloaded.getMetadata().getSizeBytes())
            .cacheControl(CacheControl.noStore())
            .header(HttpHeaders.CONTENT_DISPOSITION, disposition.toString())
            .body(new FileSystemResource(downloaded.getPath()));
    }

    @ApiOperation(value = "查询客户端登录页面模式", notes = "loginMode")
    @PostMapping(value = "/loginMode")
    public TResponse<String> queryLoginMode(@PathVariable String token) {
        RobotControlConnection controlConnection =
            controlConnectionRegistry.getActiveReadyConnectionByToken(token);
        if (controlConnection != null) {
            RobotStatus status = controlConnection.getRobotStatus();
            String loginMode = status == null ? null : status.getLoginMode();
            if (StringUtils.hasText(loginMode)) {
                return TResponse.ok(ResponseCodeEnum.SUCCESS, loginMode);
            }
            return TResponse.ok(ResponseCodeEnum.SUCCESS,
                status != null && status.isLoggedIn() ? "loggedIn" : "unavailable");
        }
        try {
            WeChatDllService weChatDllService = serviceMultiplexer.getService(token);
            return TResponse.ok(ResponseCodeEnum.SUCCESS,
                Boolean.TRUE.equals(weChatDllService.loginStatus()) ? "loggedIn" : "unavailable");
        } catch (Exception e) {
            return TResponse.fail(e.getMessage());
        }
    }

    @ApiOperation(value = "点击历史账号快速登录", notes = "WECHAT_CLICK_LOGIN")
    @PostMapping(value = {"/loginClick", "/login/click"})
    public TResponse<Boolean> clickLogin(@PathVariable String token) {
        RobotControlConnection controlConnection =
            controlConnectionRegistry.getActiveReadyConnectionByToken(token);
        if (controlConnection == null) {
            return TResponse.fail("旧协议客户端不支持一键登录");
        }
        try {
            webSocketOperationFacade.clickLogin(controlConnection);
            return new TResponse<>(ResponseCodeEnum.SUCCESS, true,
                "登录点击已投递，最终状态请通过 loginMode 或 loginStatus 确认");
        } catch (Exception e) {
            log.warn("Sending v1 quick login click failed: {}", e.getMessage());
            return TResponse.fail(e.getMessage());
        }
    }

    @ApiOperation(value = "获取登录微信信息", notes = "queryLoginWeChatInfo")
    @PostMapping(value = "/loginWeChatInfo")
    public TResponse<WxPpWcfLoginInfoResp> queryLoginWeChatInfo(@PathVariable String token) {
        RobotControlConnection controlConnection =
            controlConnectionRegistry.getActiveReadyConnectionByToken(token);
        if (controlConnection != null && controlConnection.getRobotStatus() != null) {
            RobotStatus status = controlConnection.getRobotStatus();
            WxPpWcfLoginInfoResp resp = new WxPpWcfLoginInfoResp();
            resp.setWeChatUid(defaultString(status.getWeChatUid()));
            resp.setWeChatNickname(defaultString(status.getWeChatNickname()));
            resp.setPhone(defaultString(status.getPhone()));
            resp.setHomePath(defaultString(status.getHomePath()));
            resp.setLoginMode(defaultString(status.getLoginMode()));
            return TResponse.ok(ResponseCodeEnum.SUCCESS, resp);
        }
        WeChatDllService weChatDllService = serviceMultiplexer.getService(token);
        WxPpWcfLoginInfoResp resp = weChatDllService.queryLoginWeChatInfo();
        return TResponse.ok(ResponseCodeEnum.SUCCESS, resp);
    }

    @ApiOperation(value = "获取消息类型", notes = "queryMsgTypeList")
    @PostMapping(value = "/list/msgType")
    public TResponse<List<WxPpWcfMsgTypeResp>> queryMsgTypeList(@PathVariable String token) {
        if (hasV1Connection(token)) {
            return TResponse.fail("当前 WebSocket 协议尚未支持消息类型列表查询");
        }
        WeChatDllService weChatDllService = serviceMultiplexer.getService(token);
        List<WxPpWcfMsgTypeResp> list = weChatDllService.queryMsgTypeList();
        return TResponse.ok(ResponseCodeEnum.SUCCESS, list);
    }

    @ApiOperation(value = "获取联系人", notes = "queryContactsList")
    @PostMapping(value = "/list/contacts")
    public TResponse<List<WxPpWcfContactsResp>> queryContactsList(@PathVariable String token) {
        RobotControlConnection controlConnection =
            controlConnectionRegistry.getActiveReadyConnectionByToken(token);
        if (controlConnection != null) {
            try {
                return TResponse.ok(ResponseCodeEnum.SUCCESS,
                    webSocketOperationFacade.queryContacts(controlConnection));
            } catch (Exception e) {
                log.error("Querying contacts through v1 WebSocket failed: {}", e.getMessage(), e);
                return TResponse.fail(e.getMessage());
            }
        }
        WeChatDllService weChatDllService = serviceMultiplexer.getService(token);
        List<WxPpWcfContactsResp> list = weChatDllService.queryContactsList();
        return TResponse.ok(ResponseCodeEnum.SUCCESS, list);
    }

    @ApiOperation(value = "获取可查询数据库", notes = "queryDatabaseSql")
    @PostMapping(value = "/list/dbSql")
    public TResponse<List<WxPpWcfDatabaseRowResp>> queryDatabaseSql(@PathVariable String token,
                                                                    @Validated @RequestBody WxPpWcfDatabaseSqlReq request) {
        if (hasV1Connection(token)) {
            return TResponse.fail("WebSocket 协议禁止远程执行原始 SQL");
        }
        WeChatDllService weChatDllService = serviceMultiplexer.getService(token);
        List<WxPpWcfDatabaseRowResp> list = weChatDllService.execDbQuerySql(request);
        return TResponse.ok(ResponseCodeEnum.SUCCESS, list);
    }

    @ApiOperation(value = "获取数据库所有表名称", notes = "queryDatabaseAllTableName")
    @PostMapping(value = "/list/dbTableName")
    public TResponse<List<String>> queryDatabaseAllTableName(@PathVariable String token) {
        if (hasV1Connection(token)) {
            return TResponse.fail("当前 WebSocket 协议尚未支持数据库表查询");
        }
        WeChatDllService weChatDllService = serviceMultiplexer.getService(token);
        List<String> list = weChatDllService.queryDbTableNameList();
        return TResponse.ok(ResponseCodeEnum.SUCCESS, list);
    }

    @ApiOperation(value = "获取指定数据库中的表", notes = "queryDatabaseTable")
    @PostMapping(value = "/list/dbTable")
    public TResponse<Map<String, String>> queryDatabaseTable(@PathVariable String token,
                                                             @Validated @RequestBody WxPpWcfDatabaseTableReq request) {
        if (hasV1Connection(token)) {
            return TResponse.fail("当前 WebSocket 协议尚未支持数据库表查询");
        }
        WeChatDllService weChatDllService = serviceMultiplexer.getService(token);
        List<WxPpWcfDatabaseTableResp> wxPpWcfDatabaseTableResps = weChatDllService.queryDbTableList(request);
        Map<String, String> list = wxPpWcfDatabaseTableResps.stream().collect(Collectors.toMap(
            WxPpWcfDatabaseTableResp::getSql, WxPpWcfDatabaseTableResp::getTableName
        ));
        return TResponse.ok(ResponseCodeEnum.SUCCESS, list);
    }

    // @ApiOperation(value = "获取语音消息", notes = "queryMsgTypeList")
    // @PostMapping(value = "/list/voiceMsg")
    // public TResponse<Object> queryVoiceMsg() {
    // return TResponse.ok(ResponseCodeEnum.SUCCESS, list);
    // }

    @ApiOperation(value = "查询群成员", notes = "queryGroupMember")
    @PostMapping(value = "/list/groupMember")
    public TResponse<List<WxPpWcfGroupMemberResp>> queryGroupMember(@PathVariable String token,
                                                                    @Validated @RequestBody WxPpWcfGroupMemberReq request) {
        if (hasV1Connection(token)) {
            return TResponse.fail("当前 WebSocket 协议尚未支持群成员查询");
        }
        WeChatDllService weChatDllService = serviceMultiplexer.getService(token);
        List<WxPpWcfGroupMemberResp> list = weChatDllService.queryGroupMemberList(request);
        return TResponse.ok(ResponseCodeEnum.SUCCESS, list);
    }

    @ApiOperation(value = "发送消息汇总入口", notes = "sendMsgMaster")
    @PostMapping(value = "/send/msgMaster")
    public TResponse<WxPpWcfSendTextMsgResp> sendMsgMaster(@Validated @RequestBody String jsonString) {

        return TResponse.ok(ResponseCodeEnum.SUCCESS);
    }

    @ApiOperation(value = "发送文本消息（可 @）", notes = "sendTextMsg")
    @PostMapping(value = "/send/textMsg")
    public TResponse<WxPpWcfSendTextMsgResp> sendTextMsg(@PathVariable String token,
                                                         @Validated @RequestBody WxPpWcfSendTextMsgReq request) {
        RobotControlConnection controlConnection =
            controlConnectionRegistry.getActiveReadyConnectionByToken(token);
        if (controlConnection != null) {
            try {
                webSocketOperationFacade.sendText(controlConnection, request);
                return TResponse.ok(ResponseCodeEnum.SUCCESS);
            } catch (Exception e) {
                log.error("Sending text through v1 WebSocket failed: {}", e.getMessage(), e);
                return TResponse.fail(e.getMessage());
            }
        }
        WeChatDllService weChatDllService = serviceMultiplexer.getService(token);
        WxPpWcfSendTextMsgResp resp = weChatDllService.sendTextMsg(request);
        return TResponse.ok(ResponseCodeEnum.SUCCESS, resp);
    }

    @ApiOperation(value = "发送图片消息", notes = "sendImageMsg")
    @PostMapping(value = "/send/imageMsg")
    public TResponse<WxPpWcfSendImageMsgResp> sendImageMsg(@PathVariable String token,
                                                           @Validated @RequestBody WxPpWcfSendImageMsgReq request) {
        RobotControlConnection controlConnection =
            controlConnectionRegistry.getActiveReadyConnectionByToken(token);
        if (controlConnection != null) {
            try {
                webSocketOperationFacade.sendImage(controlConnection, request);
                return TResponse.ok(ResponseCodeEnum.SUCCESS);
            } catch (Exception e) {
                log.error("Sending image through v1 WebSocket failed: {}", e.getMessage(), e);
                return TResponse.fail(e.getMessage());
            }
        }
        WeChatDllService weChatDllService = serviceMultiplexer.getService(token);
        WxPpWcfSendImageMsgResp resp = weChatDllService.sendImageMsg(request);
        return TResponse.ok(ResponseCodeEnum.SUCCESS, resp);
    }

    @ApiOperation(value = "发送文件消息", notes = "sendFileMsg")
    @PostMapping(value = "/send/fileMsg")
    public TResponse<WxPpWcfSendFileMsgResp> sendFileMsg(@PathVariable String token,
                                                         @Validated @RequestBody WxPpWcfSendFileMsgReq request) {
        RobotControlConnection controlConnection =
            controlConnectionRegistry.getActiveReadyConnectionByToken(token);
        if (controlConnection != null) {
            try {
                webSocketOperationFacade.sendFile(controlConnection, request);
                return TResponse.ok(ResponseCodeEnum.SUCCESS);
            } catch (Exception e) {
                log.error("Sending file through v1 WebSocket failed: {}", e.getMessage(), e);
                return TResponse.fail(e.getMessage());
            }
        }
        WeChatDllService weChatDllService = serviceMultiplexer.getService(token);
        WxPpWcfSendFileMsgResp resp = weChatDllService.sendFileMsg(request);
        return TResponse.ok(ResponseCodeEnum.SUCCESS, resp);
    }

    @ApiOperation(value = "发送XML消息", notes = "sendXmlMsg")
    @PostMapping(value = "/send/xmlMsg")
    public TResponse<WxPpWcfSendXmlMsgResp> sendXmlMsg(@PathVariable String token,
                                                       @Validated @RequestBody WxPpWcfSendXmlMsgReq request) {
        RobotControlConnection controlConnection =
            controlConnectionRegistry.getActiveReadyConnectionByToken(token);
        if (controlConnection != null) {
            try {
                webSocketOperationFacade.sendXml(controlConnection, request);
                return TResponse.ok(ResponseCodeEnum.SUCCESS);
            } catch (Exception e) {
                log.error("Sending XML through v1 WebSocket failed: {}", e.getMessage(), e);
                return TResponse.fail(e.getMessage());
            }
        }
        WeChatDllService weChatDllService = serviceMultiplexer.getService(token);
        WxPpWcfSendXmlMsgResp resp = weChatDllService.sendXmlMsg(request);
        return TResponse.ok(ResponseCodeEnum.SUCCESS, resp);
    }

    @ApiOperation(value = "发送表情消息", notes = "sendEmojiMsg")
    @PostMapping(value = "/send/emojiMsg")
    public TResponse<WxPpWcfSendEmojiMsgResp> sendEmojiMsg(@PathVariable String token,
                                                           @Validated @RequestBody WxPpWcfSendEmojiMsgReq request) {
        RobotControlConnection controlConnection =
            controlConnectionRegistry.getActiveReadyConnectionByToken(token);
        if (controlConnection != null) {
            try {
                webSocketOperationFacade.sendEmotion(controlConnection, request);
                return TResponse.ok(ResponseCodeEnum.SUCCESS);
            } catch (Exception e) {
                log.error("Sending emotion through v1 WebSocket failed: {}", e.getMessage(), e);
                return TResponse.fail(e.getMessage());
            }
        }
        WeChatDllService weChatDllService = serviceMultiplexer.getService(token);
        WxPpWcfSendEmojiMsgResp resp = weChatDllService.sendEmojiMsg(request);
        return TResponse.ok(ResponseCodeEnum.SUCCESS, resp);
    }

    @ApiOperation(value = "发送富文本消息", notes = "sendRichTextMsg")
    @PostMapping(value = "/send/richTextMsg")
    public TResponse<WxPpWcfSendRichTextMsgResp> sendRichTextMsg(@PathVariable String token,
                                                                 @Validated @RequestBody WxPpWcfSendRichTextMsgReq request) {
        RobotControlConnection controlConnection =
            controlConnectionRegistry.getActiveReadyConnectionByToken(token);
        if (controlConnection != null) {
            try {
                webSocketOperationFacade.sendRichText(controlConnection, request);
                return TResponse.ok(ResponseCodeEnum.SUCCESS);
            } catch (Exception e) {
                log.error("Sending rich text through v1 WebSocket failed: {}", e.getMessage(), e);
                return TResponse.fail(e.getMessage());
            }
        }
        WeChatDllService weChatDllService = serviceMultiplexer.getService(token);
        WxPpWcfSendRichTextMsgResp resp = weChatDllService.sendRichTextMsg(request);
        return TResponse.ok(ResponseCodeEnum.SUCCESS, resp);
    }

    @ApiOperation(value = "拍一拍群友", notes = "patOnePat")
    @PostMapping(value = "/patOnePat")
    public TResponse<WxPpWcfSendPatOnePatMsgResp> patOnePat(@PathVariable String token,
                                                            @Validated @RequestBody WxPpWcfPatOnePatMsgReq request) {
        RobotControlConnection controlConnection =
            controlConnectionRegistry.getActiveReadyConnectionByToken(token);
        if (controlConnection != null) {
            try {
                webSocketOperationFacade.sendPat(controlConnection, request);
                return TResponse.ok(ResponseCodeEnum.SUCCESS);
            } catch (Exception e) {
                log.error("Sending pat through v1 WebSocket failed: {}", e.getMessage(), e);
                return TResponse.fail(e.getMessage());
            }
        }
        WeChatDllService weChatDllService = serviceMultiplexer.getService(token);
        WxPpWcfSendPatOnePatMsgResp resp = weChatDllService.patOnePat(request);
        return TResponse.ok(ResponseCodeEnum.SUCCESS, resp);
    }

    // @ApiOperation(value = "撤回消息", notes = "queryMsgTypeList")
    // @PostMapping(value = "/list/msgType")
    // public TResponse<Object> queryMsgTypeList() {
    // return TResponse.ok(ResponseCodeEnum.SUCCESS, list);
    // }
    //
    // @ApiOperation(value = "转发消息", notes = "queryMsgTypeList")
    // @PostMapping(value = "/list/msgType")
    // public TResponse<Object> queryMsgTypeList() {
    // return TResponse.ok(ResponseCodeEnum.SUCCESS, list);
    // }
    //
    // @ApiOperation(value = "开启接收消息", notes = "queryMsgTypeList")
    // @PostMapping(value = "/list/msgType")
    // public TResponse<Object> queryMsgTypeList() {
    // return TResponse.ok(ResponseCodeEnum.SUCCESS, list);
    // }
    //
    // @ApiOperation(value = "关闭接收消息", notes = "queryMsgTypeList")
    // @PostMapping(value = "/list/msgType")
    // public TResponse<Object> queryMsgTypeList() {
    // return TResponse.ok(ResponseCodeEnum.SUCCESS, list);
    // }
    //

    // @ApiOperation(value = "通过好友申请", notes = "queryMsgTypeList")
    // @PostMapping(value = "/list/msgType")
    // public TResponse<WxPpSendPatOnePatMsgResp> friendApply(@Validated @RequestBody WxPpPatOnePatMsgReq request) {
    // // WxPpSendPatOnePatMsgResp resp = weChatDllService.patOnePat(request);
    // return TResponse.ok(ResponseCodeEnum.SUCCESS, resp);
    // }

    // @ApiOperation(value = "获取朋友圈消息", notes = "queryMsgTypeList")
    // @PostMapping(value = "/list/msgType")
    // public TResponse<Object> queryMsgTypeList() {
    // return TResponse.ok(ResponseCodeEnum.SUCCESS, list);
    // }
    //
    // @ApiOperation(value = "下载图片、视频、文件", notes = "queryMsgTypeList")
    // @PostMapping(value = "/list/msgType")
    // public TResponse<Object> queryMsgTypeList() {
    // return TResponse.ok(ResponseCodeEnum.SUCCESS, list);
    // }
    //
    // @ApiOperation(value = "解密图片", notes = "queryMsgTypeList")
    // @PostMapping(value = "/list/msgType")
    // public TResponse<Object> queryMsgTypeList() {
    // return TResponse.ok(ResponseCodeEnum.SUCCESS, list);
    // }
    //
    // @ApiOperation(value = "添加群成员", notes = "queryMsgTypeList")
    // @PostMapping(value = "/list/msgType")
    // public TResponse<Object> queryMsgTypeList() {
    // return TResponse.ok(ResponseCodeEnum.SUCCESS, list);
    // }
    //
    // @ApiOperation(value = "删除群成员", notes = "queryMsgTypeList")
    // @PostMapping(value = "/list/msgType")
    // public TResponse<Object> queryMsgTypeList() {
    // return TResponse.ok(ResponseCodeEnum.SUCCESS, list);
    // }
    //
    // @ApiOperation(value = "邀请群成员", notes = "queryMsgTypeList")
    // @PostMapping(value = "/list/msgType")
    // public TResponse<Object> queryMsgTypeList() {
    // return TResponse.ok(ResponseCodeEnum.SUCCESS, list);
    // }

    /**
     * 向机器人管理服务传输文件，以便后续执行文件消息发送，
     * 目前这个版本的服务暂时不管理机器人的元数据信息，因此需要调用者自行拼接具体的机器人的文件发送目录，并通过path 参数传入
     *
     * @param multipartFile 文件
     * @return 写入结果对象
     */
    @PostMapping("/upload-file")
    public TResponse<String> saveFile(
        @PathVariable String token,
        @RequestPart("file") MultipartFile multipartFile) {
        RobotControlConnection controlConnection =
            controlConnectionRegistry.getActiveReadyConnectionByToken(token);
        if (controlConnection != null) {
            try {
                return TResponse.ok(ResponseCodeEnum.SUCCESS,
                    webSocketOperationFacade.uploadFile(controlConnection, multipartFile));
            } catch (Exception e) {
                log.error("Uploading file[{}] through v1 WebSocket failed", multipartFile.getOriginalFilename(), e);
                return TResponse.fail("文件上传失败：" + e.getMessage());
            }
        }
        if (!serviceMultiplexer.isBotOnline(token)) {
            return TResponse.fail("机器人不在线");
        }
        try {
            TResponse<String> uploadResult = serviceMultiplexer.uploadStream(token, multipartFile);
            return uploadResult.getCode().equalsIgnoreCase("200") ?
                TResponse.ok(ResponseCodeEnum.SUCCESS, uploadResult.getData())
                : TResponse.fail("上传到远程Bot失败");
        } catch (Exception e) {
            log.error("Uploading file[{}] to bot with token {} has error", multipartFile.getOriginalFilename(), token, e);
            return TResponse.fail("文件上传失败：" + e.getMessage());
        }
    }


    @ApiOperation("更新机器人所在的端口")
    @PutMapping("/address")
    public TResponse<Boolean> updateBotPort(@PathVariable String token,
                                            @RequestParam(required = false) String ip,
                                            @RequestParam Integer wcfCmdPort,
                                            @RequestParam Integer helperPort,
                                            HttpServletRequest request) {
        if (!robotTokenService.isTokenAcceptable(token)) {
            return TResponse.fail("Token 已禁用或已过期");
        }
        if (hasV1Connection(token)) {
            if (serviceMultiplexer.isBotOnline(token)) {
                serviceMultiplexer.deregisterBotLocation(token);
            }
            return TResponse.fail("该 Token 已由 WebSocket v1 连接接管，旧协议注册已停用");
        }
        try {
            String ipAddress = request.getHeader("X-Forwarded-For");
            log.info("IPAddress from header X-Forwarded-For is {}", ipAddress);
            if (isInvalidIp(ipAddress)) {
                log.info("IPAddress from header X-Forwarded-For is {}, NOT VALID", ipAddress);
                ipAddress = request.getHeader("Proxy-Client-IP");
            }
            if (isInvalidIp(ipAddress)) {
                log.info("IPAddress from header Proxy-Client-IP is {}, NOT VALID", ipAddress);
                ipAddress = request.getHeader("WL-Proxy-Client-IP");
            }
            if (isInvalidIp(ipAddress)) {
                log.info("IPAddress from header WL-Proxy-Client-IP is {}, NOT VALID", ipAddress);
                ipAddress = request.getHeader("HTTP_CLIENT_IP");
            }
            if (isInvalidIp(ipAddress)) {
                log.info("IPAddress from header HTTP_CLIENT_IP is {}, NOT VALID", ipAddress);
                ipAddress = request.getHeader("HTTP_X_FORWARDED_FOR");
            }
            if (isInvalidIp(ipAddress)) {
                log.info("IPAddress from header HTTP_X_FORWARDED_FOR is {}, NOT VALID", ipAddress);
                ipAddress = request.getRemoteAddr();
                log.info("IPAddress from remote addr is {}", ipAddress);
            }


            // 处理多个IP的情况（如X-Forwarded-For可能包含代理链）
            if (ipAddress != null && ipAddress.contains(",")) {
                log.info("Got multiple ip addresses: {}", ipAddress);
                ipAddress = ipAddress.split(",")[0].trim();
                log.info("Using first one as  {}", ipAddress);
            }
            log.info("Updating bot {} to address {}:{}/{}",
                RobotTokenService.maskToken(token), ipAddress, wcfCmdPort, helperPort);
            serviceMultiplexer.registerBotLocation(token, ipAddress, wcfCmdPort, helperPort);
            if (hasV1Connection(token)) {
                serviceMultiplexer.deregisterBotLocation(token);
                log.info("Removed concurrent legacy registration after v1 took ownership: token={}",
                    RobotTokenService.maskToken(token));
                return TResponse.fail("该 Token 已由 WebSocket v1 连接接管，旧协议注册已停用");
            }
            return TResponse.ok(ResponseCodeEnum.SUCCESS, true);
        } catch (Exception e) {
            log.error("更新出错{}", e.getMessage(), e);
            return TResponse.fail("机器人注册出错：" + e.getMessage());
        }
    }

    @ApiOperation("更新机器人所在的端口")
    @DeleteMapping("/address")
    public TResponse<Boolean> updateBotPort(@PathVariable String token) {
        log.info("Updating bot {} to offline", RobotTokenService.maskToken(token));
        serviceMultiplexer.deregisterBotLocation(token);
        return TResponse.ok(ResponseCodeEnum.SUCCESS, true);
    }


    private boolean isInvalidIp(String ip) {
        return ip == null || ip.isEmpty() || "unknown".equalsIgnoreCase(ip);
    }

    private String defaultString(String value) {
        return value == null ? "" : value;
    }

    private boolean hasV1Connection(String token) {
        return controlConnectionRegistry.getActiveReadyConnectionByToken(token) != null;
    }

    private String loginQrDownloadUrl(String token, String fileId) {
        return "/wechat-ferry/" + UriUtils.encodePathSegment(token, StandardCharsets.UTF_8)
            + "/loginQrCode/" + fileId;
    }
}
