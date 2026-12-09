package com.base.admin.claim.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;

@Data
@Schema(description = "我的理赔档案一条")
public class ClaimMineItemVO {

    @Schema(description = "档案 ID")
    private Long id;

    @Schema(description = "状态")
    private String status;

    @Schema(description = "状态中文")
    private String statusLabel;

    @Schema(description = "顾客")
    private String customerName;

    @Schema(description = "产品")
    private String productName;

    @Schema(description = "现象")
    private String symptom;

    @Schema(description = "现象大类")
    private String symptomCategory;

    @Schema(description = "建议摘要")
    private String recommendationBrief;

    @Schema(description = "有综合建议时可打开免登详情")
    private String adviceToken;

    @Schema(description = "更新时间")
    private String updateTime;

    @Schema(description = "点继续追问时发回机器人的原文")
    private String followText;

    @Schema(description = "打开机器人会话并自动发送的跳转")
    private String followScheme;
}
