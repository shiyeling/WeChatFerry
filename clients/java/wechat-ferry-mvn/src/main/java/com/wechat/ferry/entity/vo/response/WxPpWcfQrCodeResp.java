package com.wechat.ferry.entity.vo.response;

import io.swagger.annotations.ApiModel;
import io.swagger.annotations.ApiModelProperty;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * 请求出参-获取登录二维码地址
 *
 * @author chandler
 * @date 2024/10/01 21:26
 */
@Data
@ApiModel(value = "WxPpWcfQrCodeResp", description = "WCF消息类型登录二维码返回参数结构体")
@NoArgsConstructor
public class WxPpWcfQrCodeResp {

    /**
     * 类型编号
     */
    @ApiModelProperty(value = "二维码地址")
    private String qrCodeUrl;

    /**
     * 类型名称
     */
    @ApiModelProperty(value = "错误消息")
    private String msg;

    /**
     * v1 登录窗口图片的服务端文件标识。旧协议返回时为空。
     */
    @ApiModelProperty(value = "登录窗口图片文件标识")
    private String fileId;

    @ApiModelProperty(value = "登录窗口图片类型")
    private String mimeType;

    @ApiModelProperty(value = "登录窗口图片过期时间")
    private String expiresAt;

    public WxPpWcfQrCodeResp(String qrCodeUrl, String msg) {
        this.qrCodeUrl = qrCodeUrl;
        this.msg = msg;
    }

}
