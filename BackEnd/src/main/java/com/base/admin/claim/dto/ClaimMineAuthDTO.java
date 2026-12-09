package com.base.admin.claim.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;

@Data
@Schema(description = "历史档案 H5 鉴权")
public class ClaimMineAuthDTO {

    @Schema(description = "钉钉免登 authCode，或 OAuth code")
    private String authCode;

    @Schema(description = "corp=JSAPI 免登，oauth=扫码/授权码")
    private String mode;

    @Schema(description = "已换到的短时会话，二次请求可只带这个")
    private String session;
}
