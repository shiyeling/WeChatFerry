package com.wechat.ferry.service;

import com.wechat.ferry.control.command.RobotControlCommandService;
import com.wechat.ferry.control.command.RobotControlCommandStatus;
import com.wechat.ferry.control.command.RobotControlCommandView;
import com.wechat.ferry.control.connection.RobotControlConnection;
import com.wechat.ferry.control.file.FileTransferResult;
import com.wechat.ferry.control.file.RobotControlFile;
import com.wechat.ferry.control.file.RobotControlFileService;
import com.wechat.ferry.entity.vo.request.WxPpWcfPatOnePatMsgReq;
import com.wechat.ferry.entity.vo.request.WxPpWcfSendEmojiMsgReq;
import com.wechat.ferry.entity.vo.request.WxPpWcfSendImageMsgReq;
import com.wechat.ferry.entity.vo.request.WxPpWcfSendRichTextMsgReq;
import com.wechat.ferry.entity.vo.request.WxPpWcfSendTextMsgReq;
import com.wechat.ferry.entity.vo.request.WxPpWcfSendXmlMsgReq;
import com.wechat.ferry.entity.vo.response.WxPpWcfContactsResp;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.mock.web.MockMultipartFile;

import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.nio.file.Paths;
import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class RobotWebSocketOperationFacadeTest {

    @Mock
    private RobotControlCommandService commandService;

    @Mock
    private RobotControlFileService fileService;

    private RobotWebSocketOperationFacade facade;
    private RobotControlConnection connection;

    @BeforeEach
    void setUp() {
        facade = new RobotWebSocketOperationFacade(commandService, fileService);
        connection = org.mockito.Mockito.mock(RobotControlConnection.class);
        when(connection.getClientId()).thenReturn("robot-1");
    }

    @Test
    void queryContactsUsesPaginatedWebSocketCommandsAndMapsLegacyFields() {
        when(connection.getCommandTypes()).thenReturn(new LinkedHashSet<>(Arrays.asList(
            "LIST_CONTACTS", "LIST_GROUPS"
        )));
        when(commandService.executeAndWait(eq("robot-1"), eq("LIST_CONTACTS"), any(), isNull(), anyLong()))
            .thenReturn(successView(contactData()));
        when(commandService.executeAndWait(eq("robot-1"), eq("LIST_GROUPS"), any(), isNull(), anyLong()))
            .thenReturn(successView(groupData()));

        List<WxPpWcfContactsResp> result = facade.queryContacts(connection);

        assertThat(result).hasSize(2);
        WxPpWcfContactsResp contact = result.get(0);
        assertThat(contact.getWeChatUid()).isEqualTo("wxid_contact");
        assertThat(contact.getWeChatNo()).isEqualTo("contact_alias");
        assertThat(contact.getWeChatNickname()).isEqualTo("联系人");
        assertThat(contact.getWeChatRemark()).isEqualTo("备注");
        assertThat(contact.getHeadImgUrl()).isEqualTo("https://example/avatar.png");
        assertThat(result.get(1).getWeChatUid()).isEqualTo("123@chatroom");
        assertThat(result.get(1).getWeChatNickname()).isEqualTo("测试群");
    }

    @Test
    void sendTextMapsRequestAndMentionedUsersToSendTextCommand() {
        WxPpWcfSendTextMsgReq request = new WxPpWcfSendTextMsgReq();
        request.setRecipient("wxid_receiver");
        request.setMsgText("你好");
        request.setIsAtAll(false);
        request.setAtUsers(Collections.singletonList("wxid_a"));
        when(commandService.executeAndWait(eq("robot-1"), eq("SEND_TEXT"), any(), isNull(), anyLong()))
            .thenReturn(successView(Collections.emptyMap()));

        facade.sendText(connection, request);

        ArgumentCaptor<Map<String, Object>> payloadCaptor = mapCaptor();
        verify(commandService).executeAndWait(
            eq("robot-1"), eq("SEND_TEXT"), payloadCaptor.capture(), isNull(), anyLong()
        );
        assertThat(payloadCaptor.getValue().get("receiverWxid")).isEqualTo("wxid_receiver");
        assertThat(payloadCaptor.getValue().get("text")).isEqualTo("你好");
        assertThat(payloadCaptor.getValue().get("mentionedWxids"))
            .isEqualTo(Collections.singletonList("wxid_a"));
    }

    @Test
    void sendImageReusesFileIdUploadedThroughWebSocket() {
        WxPpWcfSendImageMsgReq request = new WxPpWcfSendImageMsgReq();
        request.setRecipient("wxid_receiver");
        request.setResourcePath(RobotWebSocketOperationFacade.V1_FILE_SCHEME + "client-file-1");
        when(commandService.executeAndWait(eq("robot-1"), eq("SEND_IMAGE"), any(), isNull(), anyLong()))
            .thenReturn(successView(Collections.emptyMap()));

        facade.sendImage(connection, request);

        verifyNoInteractions(fileService);
        ArgumentCaptor<Map<String, Object>> payloadCaptor = mapCaptor();
        verify(commandService).executeAndWait(
            eq("robot-1"), eq("SEND_IMAGE"), payloadCaptor.capture(), isNull(), anyLong()
        );
        assertThat(payloadCaptor.getValue().get("fileId")).isEqualTo("client-file-1");
    }

    @Test
    void uploadFileTransfersBytesAndReturnsOpaqueV1Reference() throws Exception {
        MockMultipartFile file = new MockMultipartFile(
            "file", "photo.jpg", "image/jpeg", new byte[]{1, 2, 3}
        );
        when(fileService.sendFileToClient(
            eq("robot-1"), eq("photo.jpg"), eq("image/jpeg"), any(byte[].class), isNull()
        )).thenReturn(new FileTransferResult(
            "transfer-1", "client-file-1", "photo.jpg", "image/jpeg", 3, "hash", "2026-12-28T18:00:00Z"
        ));

        String reference = facade.uploadFile(connection, file);

        assertThat(reference).isEqualTo(RobotWebSocketOperationFacade.V1_FILE_SCHEME + "client-file-1");
        verify(fileService).sendFileToClient(
            eq("robot-1"), eq("photo.jpg"), eq("image/jpeg"), any(byte[].class), isNull()
        );
    }

    @Test
    void sendXmlMapsLegacyFieldsAndCoverReference() {
        WxPpWcfSendXmlMsgReq request = new WxPpWcfSendXmlMsgReq();
        request.setRecipient("wxid_receiver");
        request.setXmlContent("<xml>raw</xml>");
        request.setXmlType("33");
        request.setResourcePath("v1-file://cover-1");
        when(commandService.executeAndWait(eq("robot-1"), eq("SEND_XML"), any(), isNull(), anyLong()))
            .thenReturn(successView(Collections.emptyMap()));

        facade.sendXml(connection, request);

        ArgumentCaptor<Map<String, Object>> payloadCaptor = mapCaptor();
        verify(commandService).executeAndWait(
            eq("robot-1"), eq("SEND_XML"), payloadCaptor.capture(), isNull(), anyLong()
        );
        assertThat(payloadCaptor.getValue())
            .containsEntry("receiverWxid", "wxid_receiver")
            .containsEntry("xmlContent", "<xml>raw</xml>")
            .containsEntry("xmlType", 33L)
            .containsEntry("coverFileId", "cover-1");
    }

    @Test
    void sendEmotionMapsFileReference() {
        WxPpWcfSendEmojiMsgReq request = new WxPpWcfSendEmojiMsgReq();
        request.setRecipient("wxid_receiver");
        request.setResourcePath("v1-file://emotion-1");
        when(commandService.executeAndWait(eq("robot-1"), eq("SEND_EMOTION"), any(), isNull(), anyLong()))
            .thenReturn(successView(Collections.emptyMap()));

        facade.sendEmotion(connection, request);

        ArgumentCaptor<Map<String, Object>> payloadCaptor = mapCaptor();
        verify(commandService).executeAndWait(
            eq("robot-1"), eq("SEND_EMOTION"), payloadCaptor.capture(), isNull(), anyLong()
        );
        assertThat(payloadCaptor.getValue())
            .containsEntry("receiverWxid", "wxid_receiver")
            .containsEntry("fileId", "emotion-1");
    }

    @Test
    void sendRichTextAndPatUseProtocolPayloadNames() {
        WxPpWcfSendRichTextMsgReq rich = new WxPpWcfSendRichTextMsgReq();
        rich.setRecipient("wxid_receiver");
        rich.setName("名称");
        rich.setTitle("标题");
        rich.setJumpUrl("https://example.test/item");
        WxPpWcfPatOnePatMsgReq pat = new WxPpWcfPatOnePatMsgReq();
        pat.setRecipient("123@chatroom");
        pat.setPatUser("wxid_target");
        when(commandService.executeAndWait(eq("robot-1"), eq("SEND_RICH_TEXT"), any(), isNull(), anyLong()))
            .thenReturn(successView(Collections.emptyMap()));
        when(commandService.executeAndWait(eq("robot-1"), eq("SEND_PAT"), any(), isNull(), anyLong()))
            .thenReturn(successView(Collections.emptyMap()));

        facade.sendRichText(connection, rich);
        facade.sendPat(connection, pat);

        ArgumentCaptor<Map<String, Object>> payloadCaptor = mapCaptor();
        verify(commandService).executeAndWait(
            eq("robot-1"), eq("SEND_RICH_TEXT"), payloadCaptor.capture(), isNull(), anyLong()
        );
        assertThat(payloadCaptor.getValue())
            .containsEntry("title", "标题")
            .containsEntry("account", "")
            .containsEntry("jumpUrl", "https://example.test/item");
        verify(commandService).executeAndWait(
            eq("robot-1"), eq("SEND_PAT"), payloadCaptor.capture(), isNull(), anyLong()
        );
        assertThat(payloadCaptor.getValue())
            .containsEntry("roomId", "123@chatroom")
            .containsEntry("targetWxid", "wxid_target");
    }

    @Test
    void captureLoginQrValidatesFileCommandAndReturnsOpaqueMetadata() {
        when(commandService.executeAndWait(eq("robot-1"), eq("GET_LOGIN_QR"), any(), isNull(), anyLong()))
            .thenReturn(successView(Collections.singletonMap("fileId", "qr-file-1")));
        RobotControlFile qrFile = RobotControlFile.builder()
            .fileId("qr-file-1")
            .clientId("robot-1")
            .purpose("LOGIN_QR")
            .relatedCommandId("command-1")
            .fileName("login-qr.png")
            .mimeType("image/png")
            .sizeBytes(128)
            .expiresAt(Instant.parse("2026-12-30T02:00:00Z"))
            .build();
        when(fileService.loadFile("qr-file-1"))
            .thenReturn(new RobotControlFileService.DownloadedFile(qrFile, Paths.get("unused")));

        RobotWebSocketOperationFacade.LoginQrCapture capture = facade.captureLoginQr(connection);

        assertThat(capture.getFileId()).isEqualTo("qr-file-1");
        assertThat(capture.getMimeType()).isEqualTo("image/png");
        assertThat(capture.getExpiresAt()).isEqualTo("2026-12-30T02:00:00Z");
    }

    private RobotControlCommandView successView(Map<String, Object> data) {
        return RobotControlCommandView.builder()
            .commandId("command-1")
            .status(RobotControlCommandStatus.SUCCEEDED)
            .resultStatus(RobotControlCommandStatus.SUCCEEDED)
            .resultCode("OK")
            .resultData(data)
            .terminal(true)
            .build();
    }

    private Map<String, Object> contactData() {
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("wxid", "wxid_contact");
        item.put("wechatId", "contact_alias");
        item.put("nickname", "联系人");
        item.put("remark", "备注");
        item.put("avatarUrl", "https://example/avatar.png");
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("total", 1);
        data.put("nextOffset", 1);
        data.put("items", Collections.singletonList(item));
        return data;
    }

    private Map<String, Object> groupData() {
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("wxid", "123@chatroom");
        item.put("name", "测试群");
        item.put("nickname", "测试群原名");
        item.put("remark", "");
        item.put("avatarUrl", "https://example/group.png");
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("total", 1);
        data.put("nextOffset", 1);
        data.put("items", Collections.singletonList(item));
        return data;
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private ArgumentCaptor<Map<String, Object>> mapCaptor() {
        return (ArgumentCaptor) ArgumentCaptor.forClass(Map.class);
    }
}
