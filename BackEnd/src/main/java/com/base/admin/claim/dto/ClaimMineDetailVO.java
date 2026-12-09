package com.base.admin.claim.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;

@Data
@Schema(description = "我的理赔档案详情")
public class ClaimMineDetailVO {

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

    @Schema(description = "门店")
    private String storeName;

    @Schema(description = "现象")
    private String symptom;

    @Schema(description = "现象大类")
    private String symptomCategory;

    @Schema(description = "综合建议全文")
    private String recommendation;

    @Schema(description = "免登建议页 token")
    private String adviceToken;

    @Schema(description = "追问时发回机器人的原文")
    private String followText;

    @Schema(description = "打开机器人会话的跳转")
    private String followScheme;
}
