package com.base.admin.claim.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;

import java.util.ArrayList;
import java.util.List;

@Data
@Schema(description = "我的理赔档案列表")
public class ClaimMinePageVO {

    @Schema(description = "短时会话，后续列表/详情带上")
    private String session;

    @Schema(description = "当前钉钉用户 userid")
    private String senderId;

    @Schema(description = "理赔机器人 RobotCode")
    private String robotCode;

    @Schema(description = "档案列表")
    private List<ClaimMineItemVO> items = new ArrayList<>();
}
