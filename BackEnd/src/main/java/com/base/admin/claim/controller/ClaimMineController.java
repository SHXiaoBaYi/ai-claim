package com.base.admin.claim.controller;

import com.base.admin.claim.dto.ClaimMineAuthDTO;
import com.base.admin.claim.dto.ClaimMineBootstrapVO;
import com.base.admin.claim.dto.ClaimMineDetailVO;
import com.base.admin.claim.dto.ClaimMineFollowVO;
import com.base.admin.claim.dto.ClaimMinePageVO;
import com.base.admin.claim.service.ClaimMineService;
import com.base.admin.common.Result;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@Tag(name = "我的理赔档案", description = "钉钉快捷入口打开，钉钉免登，不走后台账号")
@RestController
@RequestMapping("/claim/mine")
@RequiredArgsConstructor
public class ClaimMineController {

    private final ClaimMineService mineService;

    @Operation(summary = "H5 启动配置：JSAPI 签名与 OAuth 兜底")
    @GetMapping("/bootstrap")
    public Result<ClaimMineBootstrapVO> bootstrap(@RequestParam(required = false) String url) {
        return Result.ok(mineService.bootstrap(url));
    }

    @Operation(summary = "免登并拉取我的档案列表")
    @PostMapping("/open")
    public Result<ClaimMinePageVO> open(@RequestBody ClaimMineAuthDTO dto) {
        return Result.ok(mineService.open(dto));
    }

    @Operation(summary = "用短时会话刷新列表")
    @PostMapping("/list")
    public Result<ClaimMinePageVO> list(@RequestBody ClaimMineAuthDTO dto) {
        return Result.ok(mineService.list(dto));
    }

    @Operation(summary = "档案详情")
    @PostMapping("/{id}")
    public Result<ClaimMineDetailVO> detail(@PathVariable Long id, @RequestBody ClaimMineAuthDTO dto) {
        return Result.ok(mineService.detail(id, dto));
    }

    @Operation(summary = "继续追问：载入档案并推送到机器人单聊")
    @PostMapping("/{id}/follow")
    public Result<ClaimMineFollowVO> follow(@PathVariable Long id, @RequestBody ClaimMineAuthDTO dto) {
        return Result.ok(mineService.follow(id, dto));
    }
}
