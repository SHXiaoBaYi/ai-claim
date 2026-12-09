package com.base.admin.claim.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;

@Data
@Schema(description = "历史档案继续追问结果")
public class ClaimMineFollowVO {

    @Schema(description = "档案 ID")
    private Long id;

    @Schema(description = "机器人侧回复正文")
    private String reply;

    @Schema(description = "是否已推送到钉钉单聊")
    private Boolean pushed;

    @Schema(description = "追问原文，推送失败时可手动发")
    private String followText;

    @Schema(description = "打开机器人会话的跳转（手机端可用）")
    private String followScheme;

    @Schema(description = "提示文案")
    private String tip;
}
