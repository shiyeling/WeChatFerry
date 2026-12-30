package com.wechat.ferry.controller;

import com.wechat.ferry.control.connection.RobotControlConnection;
import com.wechat.ferry.control.connection.RobotControlConnectionRegistry;
import com.wechat.ferry.controller.ws.dto.RobotStatus;
import com.wechat.ferry.entity.TResponse;
import com.wechat.ferry.entity.vo.request.WxPpWcfPatOnePatMsgReq;
import com.wechat.ferry.entity.vo.request.WxPpWcfSendEmojiMsgReq;
import com.wechat.ferry.entity.vo.request.WxPpWcfSendFileMsgReq;
import com.wechat.ferry.entity.vo.request.WxPpWcfSendImageMsgReq;
import com.wechat.ferry.entity.vo.request.WxPpWcfSendRichTextMsgReq;
import com.wechat.ferry.entity.vo.request.WxPpWcfSendTextMsgReq;
import com.wechat.ferry.entity.vo.request.WxPpWcfSendXmlMsgReq;
import com.wechat.ferry.entity.vo.response.WxPpWcfContactsResp;
import com.wechat.ferry.entity.vo.response.WxPpWcfLoginInfoResp;
import com.wechat.ferry.entity.vo.response.WxPpWcfQrCodeResp;
import com.wechat.ferry.service.RobotTokenService;
import com.wechat.ferry.service.RobotWebSocketOperationFacade;
import com.wechat.ferry.service.WeChatDllService;
import com.wechat.ferry.service.impl.WcfServiceMultiplexerV2;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.mock.web.MockHttpServletRequest;

import java.util.Collections;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class WcfMultiplexControllerV2StatusTest {

    @Mock
    private WcfServiceMultiplexerV2 serviceMultiplexer;

    @Mock
    private RobotTokenService robotTokenService;

    @Mock
    private RobotControlConnectionRegistry controlConnectionRegistry;

    @Mock
    private RobotWebSocketOperationFacade webSocketOperationFacade;

    @InjectMocks
    private WcfMultiplexControllerV2 controller;

    @Test
    void loginStatusReadsReportedV1StatusBeforeLegacyNng() {
        RobotControlConnection connection = mock(RobotControlConnection.class);
        RobotStatus status = new RobotStatus();
        status.setLoggedIn(true);
        when(controlConnectionRegistry.getActiveReadyConnectionByToken("token-1")).thenReturn(connection);
        when(connection.getRobotStatus()).thenReturn(status);

        TResponse<Boolean> response = controller.loginStatus("token-1");

        assertThat(response.getCode()).isEqualTo("200");
        assertThat(response.getData()).isTrue();
        verifyNoInteractions(serviceMultiplexer);
    }

    @Test
    void loginStatusFallsBackToLegacyServiceWhenNoV1ConnectionExists() {
        WeChatDllService legacyService = mock(WeChatDllService.class);
        when(controlConnectionRegistry.getActiveReadyConnectionByToken("token-legacy")).thenReturn(null);
        when(serviceMultiplexer.getService("token-legacy")).thenReturn(legacyService);
        when(legacyService.loginStatus()).thenReturn(true);

        TResponse<Boolean> response = controller.loginStatus("token-legacy");

        assertThat(response.getCode()).isEqualTo("200");
        assertThat(response.getData()).isTrue();
    }

    @Test
    void loginInfoMapsV1ReportedAccountWithoutLegacyCall() {
        RobotControlConnection connection = mock(RobotControlConnection.class);
        RobotStatus status = new RobotStatus();
        status.setWeChatUid("wxid_v1");
        status.setWeChatNickname("V1 机器人");
        status.setPhone("13800000000");
        status.setHomePath("C:/wcf");
        when(controlConnectionRegistry.getActiveReadyConnectionByToken("token-v1")).thenReturn(connection);
        when(connection.getRobotStatus()).thenReturn(status);

        TResponse<WxPpWcfLoginInfoResp> response = controller.queryLoginWeChatInfo("token-v1");

        assertThat(response.getCode()).isEqualTo("200");
        assertThat(response.getData().getWeChatUid()).isEqualTo("wxid_v1");
        assertThat(response.getData().getWeChatNickname()).isEqualTo("V1 机器人");
        assertThat(response.getData().getPhone()).isEqualTo("13800000000");
        assertThat(response.getData().getHomePath()).isEqualTo("C:/wcf");
        verifyNoInteractions(serviceMultiplexer);
    }

    @Test
    void connectedV1RobotRoutesContactsMessagesAndUploadThroughWebSocketFacade() throws Exception {
        RobotControlConnection connection = mock(RobotControlConnection.class);
        when(controlConnectionRegistry.getActiveReadyConnectionByToken("token-v1")).thenReturn(connection);
        WxPpWcfContactsResp contact = new WxPpWcfContactsResp();
        contact.setWeChatUid("wxid_contact");
        when(webSocketOperationFacade.queryContacts(connection))
            .thenReturn(Collections.singletonList(contact));
        when(webSocketOperationFacade.uploadFile(
            org.mockito.ArgumentMatchers.eq(connection), org.mockito.ArgumentMatchers.any()
        )).thenReturn("v1-file://client-file-1");

        WxPpWcfSendTextMsgReq text = new WxPpWcfSendTextMsgReq();
        text.setRecipient("wxid_receiver");
        text.setMsgText("hello");
        WxPpWcfSendImageMsgReq image = new WxPpWcfSendImageMsgReq();
        image.setRecipient("wxid_receiver");
        image.setResourcePath("v1-file://image-1");
        WxPpWcfSendFileMsgReq file = new WxPpWcfSendFileMsgReq();
        file.setRecipient("wxid_receiver");
        file.setResourcePath("v1-file://file-1");
        MockMultipartFile upload = new MockMultipartFile(
            "file", "photo.jpg", "image/jpeg", new byte[]{1, 2, 3}
        );

        TResponse<List<WxPpWcfContactsResp>> contactsResponse = controller.queryContactsList("token-v1");
        TResponse<?> textResponse = controller.sendTextMsg("token-v1", text);
        TResponse<?> imageResponse = controller.sendImageMsg("token-v1", image);
        TResponse<?> fileResponse = controller.sendFileMsg("token-v1", file);
        TResponse<String> uploadResponse = controller.saveFile("token-v1", upload);

        assertThat(contactsResponse.getData()).extracting(WxPpWcfContactsResp::getWeChatUid)
            .containsExactly("wxid_contact");
        assertThat(textResponse.getCode()).isEqualTo("200");
        assertThat(imageResponse.getCode()).isEqualTo("200");
        assertThat(fileResponse.getCode()).isEqualTo("200");
        assertThat(uploadResponse.getData()).isEqualTo("v1-file://client-file-1");
        verify(webSocketOperationFacade).sendText(connection, text);
        verify(webSocketOperationFacade).sendImage(connection, image);
        verify(webSocketOperationFacade).sendFile(connection, file);
        verify(webSocketOperationFacade).uploadFile(
            org.mockito.ArgumentMatchers.eq(connection), org.mockito.ArgumentMatchers.any()
        );
        verifyNoInteractions(serviceMultiplexer);
    }

    @Test
    void v1RoutesExtendedMessagesLoginClickAndWindowCaptureToFacade() throws Exception {
        RobotControlConnection connection = mock(RobotControlConnection.class);
        when(controlConnectionRegistry.getActiveReadyConnectionByToken("token-v1")).thenReturn(connection);
        when(webSocketOperationFacade.captureLoginQr(connection)).thenReturn(
            new RobotWebSocketOperationFacade.LoginQrCapture(
                "qr-file-1", "login-qr.png", "image/png", 128, "2026-12-30T02:00:00Z"
            )
        );

        WxPpWcfSendXmlMsgReq xml = new WxPpWcfSendXmlMsgReq();
        xml.setRecipient("wxid_receiver");
        xml.setXmlContent("<xml/>");
        xml.setXmlType("33");
        WxPpWcfSendEmojiMsgReq emotion = new WxPpWcfSendEmojiMsgReq();
        emotion.setRecipient("wxid_receiver");
        emotion.setResourcePath("v1-file://emotion-1");
        WxPpWcfSendRichTextMsgReq rich = new WxPpWcfSendRichTextMsgReq();
        rich.setRecipient("wxid_receiver");
        WxPpWcfPatOnePatMsgReq pat = new WxPpWcfPatOnePatMsgReq();
        pat.setRecipient("123@chatroom");
        pat.setPatUser("wxid_target");

        assertThat(controller.sendXmlMsg("token-v1", xml).getCode()).isEqualTo("200");
        assertThat(controller.sendEmojiMsg("token-v1", emotion).getCode()).isEqualTo("200");
        assertThat(controller.sendRichTextMsg("token-v1", rich).getCode()).isEqualTo("200");
        assertThat(controller.patOnePat("token-v1", pat).getCode()).isEqualTo("200");
        assertThat(controller.clickLogin("token-v1").getData()).isTrue();

        TResponse<WxPpWcfQrCodeResp> qr = controller.queryLoginQrCode("token-v1");
        assertThat(qr.getCode()).isEqualTo("200");
        assertThat(qr.getData().getFileId()).isEqualTo("qr-file-1");
        assertThat(qr.getData().getQrCodeUrl())
            .isEqualTo("/wechat-ferry/token-v1/loginQrCode/qr-file-1");
        assertThat(qr.getData().getMimeType()).isEqualTo("image/png");

        verify(webSocketOperationFacade).sendXml(connection, xml);
        verify(webSocketOperationFacade).sendEmotion(connection, emotion);
        verify(webSocketOperationFacade).sendRichText(connection, rich);
        verify(webSocketOperationFacade).sendPat(connection, pat);
        verify(webSocketOperationFacade).clickLogin(connection);
        verify(webSocketOperationFacade).captureLoginQr(connection);
        verifyNoInteractions(serviceMultiplexer);
    }

    @Test
    void rejectsLegacyAddressRegistrationWhenV1ConnectionOwnsToken() {
        RobotControlConnection connection = mock(RobotControlConnection.class);
        when(robotTokenService.isTokenAcceptable("token-v1")).thenReturn(true);
        when(controlConnectionRegistry.getActiveReadyConnectionByToken("token-v1")).thenReturn(connection);
        when(serviceMultiplexer.isBotOnline("token-v1")).thenReturn(true);

        TResponse<Boolean> response = controller.updateBotPort(
            "token-v1", null, 12345, 12346, new MockHttpServletRequest()
        );

        assertThat(response.getCode()).isEqualTo("500");
        assertThat(response.getMsg()).contains("v1");
        verify(serviceMultiplexer).deregisterBotLocation("token-v1");
        verify(serviceMultiplexer, org.mockito.Mockito.never())
            .registerBotLocation(org.mockito.ArgumentMatchers.anyString(),
                org.mockito.ArgumentMatchers.anyString(),
                org.mockito.ArgumentMatchers.anyInt(), org.mockito.ArgumentMatchers.anyInt());
    }
}
