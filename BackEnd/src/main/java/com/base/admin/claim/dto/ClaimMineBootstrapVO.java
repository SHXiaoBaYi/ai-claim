package com.base.admin.claim.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;

@Data
@Schema(description = "历史档案 H5 启动配置")
public class ClaimMineBootstrapVO {

    @Schema(description = "企业 corpId，JSAPI 免登用")
    private String corpId;

    @Schema(description = "应用 agentId，dd.config 用")
    private String agentId;

    @Schema(description = "扫码/OAuth 用的 ClientId")
    private String clientId;

    @Schema(description = "理赔机器人 RobotCode，回会话追问用")
    private String robotCode;

    @Schema(description = "JSAPI 签名用时间戳")
    private String timeStamp;

    @Schema(description = "JSAPI 随机串")
    private String nonceStr;

    @Schema(description = "JSAPI 签名")
    private String signature;

    @Schema(description = "当前页完整 URL（参与签名，不含 hash）")
    private String url;

    @Schema(description = "OAuth 兜底地址，JSAPI 失败时跳转")
    private String oauthUrl;
}
