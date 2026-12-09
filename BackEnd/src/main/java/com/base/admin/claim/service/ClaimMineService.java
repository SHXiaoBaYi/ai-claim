package com.base.admin.claim.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.base.admin.claim.ClaimDingTalkBridge;
import com.base.admin.claim.ClaimProperties;
import com.base.admin.claim.domain.ClaimCase;
import com.base.admin.claim.domain.ClaimRobot;
import com.base.admin.claim.dto.ClaimMineAuthDTO;
import com.base.admin.claim.dto.ClaimMineBootstrapVO;
import com.base.admin.claim.dto.ClaimMineDetailVO;
import com.base.admin.claim.dto.ClaimMineFollowVO;
import com.base.admin.claim.dto.ClaimMineItemVO;
import com.base.admin.claim.dto.ClaimMinePageVO;
import com.base.admin.claim.mapper.ClaimCaseMapper;
import com.base.admin.claim.mapper.ClaimRobotMapper;
import com.base.admin.claim.support.ClaimTexts;
import com.base.admin.exception.BusinessException;
import com.base.admin.service.DingTalkAppService;
import com.base.admin.service.DingTalkAuthService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

@Service
@RequiredArgsConstructor
public class ClaimMineService {

    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm");

    private final ClaimCaseMapper caseMapper;
    private final ClaimRobotMapper robotMapper;
    private final ClaimProperties claimProperties;
    private final ClaimMineSessionStore sessionStore;
    private final ClaimConversationService conversationService;
    private final ObjectProvider<ClaimDingTalkBridge> dingTalkBridge;
    private final DingTalkAppService dingTalkAppService;
    private final DingTalkAuthService dingTalkAuthService;
    private final ObjectMapper objectMapper;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();

    private volatile String jsapiTicket = "";
    private volatile long jsapiTicketUntil;

    public ClaimMineBootstrapVO bootstrap(String pageUrl) {
        DingTalkAppService.Stored app = dingTalkAppService.storedApp();
        if (app == null || !StringUtils.hasText(app.corpId()) || !StringUtils.hasText(app.agentId())) {
            throw new BusinessException("请先在「系统管理 → 钉钉应用配置」填写 CorpId 和 AgentId，历史档案页才能免登");
        }
        String url = normalizeUrl(pageUrl);
        if (url.isBlank()) {
            url = siteBase() + "/claim/mine";
        }
        String nonce = UUID.randomUUID().toString().replace("-", "").substring(0, 16);
        String timeStamp = String.valueOf(System.currentTimeMillis() / 1000);
        String ticket = jsapiTicket(app);
        String signature = sign(ticket, nonce, timeStamp, url);

        ClaimMineBootstrapVO vo = new ClaimMineBootstrapVO();
        vo.setCorpId(app.corpId());
        vo.setAgentId(app.agentId());
        vo.setClientId(app.clientId());
        vo.setRobotCode(robotCode());
        vo.setTimeStamp(timeStamp);
        vo.setNonceStr(nonce);
        vo.setSignature(signature);
        vo.setUrl(url);
        // OAuth 回调必须是干净地址（开放平台「重定向 URL」常按精确路径配置），不要带 corpId 查询串
        vo.setOauthUrl(oauthUrl(app.clientId(), siteBase() + "/claim/mine"));
        return vo;
    }

    public ClaimMinePageVO open(ClaimMineAuthDTO dto) {
        String senderId = resolveSender(dto);
        ClaimMinePageVO page = new ClaimMinePageVO();
        page.setSession(sessionStore.create(senderId));
        page.setSenderId(senderId);
        page.setRobotCode(robotCode());
        page.setItems(listItems(senderId, 30));
        return page;
    }

    public ClaimMinePageVO list(ClaimMineAuthDTO dto) {
        String senderId = requireSender(dto);
        ClaimMinePageVO page = new ClaimMinePageVO();
        page.setSession(ClaimTexts.blank(dto.getSession()) ? sessionStore.create(senderId) : dto.getSession().trim());
        page.setSenderId(senderId);
        page.setRobotCode(robotCode());
        page.setItems(listItems(senderId, 30));
        return page;
    }

    public ClaimMineDetailVO detail(Long id, ClaimMineAuthDTO dto) {
        String senderId = requireSender(dto);
        ClaimCase claim = caseMapper.selectById(id);
        if (claim == null || !senderId.equals(ClaimTexts.empty(claim.getSenderId()))) {
            throw new BusinessException("没有这张档案，或不属于当前账号");
        }
        ClaimMineDetailVO vo = new ClaimMineDetailVO();
        vo.setId(claim.getId());
        vo.setStatus(ClaimTexts.empty(claim.getStatus()));
        vo.setStatusLabel(statusLabel(claim.getStatus()));
        vo.setCustomerName(ClaimTexts.empty(claim.getCustomerName()));
        vo.setProductName(ClaimTexts.empty(claim.getProductName()));
        vo.setStoreName(ClaimTexts.empty(claim.getStoreName()));
        vo.setSymptom(ClaimTexts.empty(claim.getSymptom()));
        vo.setSymptomCategory(ClaimTexts.empty(claim.getSymptomCategory()));
        vo.setRecommendation(ClaimTexts.empty(claim.getRecommendation()));
        vo.setAdviceToken(ClaimTexts.empty(claim.getReferenceToken()));
        String follow = "追问 #" + claim.getId();
        vo.setFollowText(follow);
        vo.setFollowScheme(followScheme(follow));
        return vo;
    }

    /**
     * H5「继续追问」：服务端载入档案并 OTO 推到机器人单聊。
     * 不依赖 PC 常失败的 jump_to_robot_chat。
     */
    public ClaimMineFollowVO follow(Long id, ClaimMineAuthDTO dto) {
        String senderId = requireSender(dto);
        String follow = "追问 #" + id;
        String reply = conversationService.followFromMine(senderId, id);
        boolean pushed = false;
        ClaimDingTalkBridge bridge = dingTalkBridge.getIfAvailable();
        if (bridge != null) {
            pushed = bridge.pushOtoText(senderId, reply);
        }
        ClaimMineFollowVO vo = new ClaimMineFollowVO();
        vo.setId(id);
        vo.setReply(reply);
        vo.setPushed(pushed);
        vo.setFollowText(follow);
        vo.setFollowScheme(followScheme(follow));
        vo.setTip(pushed
                ? "已载入档案并推送到理赔机器人会话，请回到机器人查看回复。"
                : "已载入档案，但推送到钉钉失败。请回到理赔机器人，手动发送「" + follow + "」。");
        return vo;
    }

    private String resolveSender(ClaimMineAuthDTO dto) {
        if (dto != null && !ClaimTexts.blank(dto.getSession())) {
            String cached = sessionStore.require(dto.getSession());
            if (!cached.isBlank()) {
                return cached;
            }
        }
        String code = dto == null ? "" : ClaimTexts.empty(dto.getAuthCode());
        if (code.isBlank()) {
            throw new BusinessException("请先完成钉钉免登");
        }
        String mode = dto == null ? "" : ClaimTexts.empty(dto.getMode()).toLowerCase(Locale.ROOT);
        if ("oauth".equals(mode)) {
            DingTalkAuthService.UserProfile profile = dingTalkAuthService.resolveByAuthCode(code);
            String userid = ClaimTexts.empty(profile.corpUserId());
            if (userid.isBlank()) {
                throw new BusinessException("钉钉授权未拿到企业 userid，无法匹配理赔档案");
            }
            return userid;
        }
        return dingTalkAuthService.resolveByCorpAuthCode(code).userid();
    }

    private String requireSender(ClaimMineAuthDTO dto) {
        if (dto != null && !ClaimTexts.blank(dto.getSession())) {
            String cached = sessionStore.require(dto.getSession());
            if (!cached.isBlank()) {
                return cached;
            }
        }
        return resolveSender(dto);
    }

    private List<ClaimMineItemVO> listItems(String senderId, int limit) {
        int size = Math.max(1, Math.min(limit, 50));
        List<ClaimCase> rows = caseMapper.selectList(new LambdaQueryWrapper<ClaimCase>()
                .eq(ClaimCase::getSenderId, senderId)
                .orderByDesc(ClaimCase::getId)
                .last("limit " + size));
        List<ClaimMineItemVO> items = new ArrayList<>();
        for (ClaimCase row : rows) {
            ClaimMineItemVO item = new ClaimMineItemVO();
            item.setId(row.getId());
            item.setStatus(ClaimTexts.empty(row.getStatus()));
            item.setStatusLabel(statusLabel(row.getStatus()));
            item.setCustomerName(ClaimTexts.empty(row.getCustomerName()));
            item.setProductName(ClaimTexts.empty(row.getProductName()));
            item.setSymptom(ClaimTexts.empty(row.getSymptom()));
            item.setSymptomCategory(ClaimTexts.empty(row.getSymptomCategory()));
            item.setRecommendationBrief(ClaimTexts.clip(ClaimTexts.empty(row.getRecommendation()).replace('\n', ' '), 80));
            item.setAdviceToken(ClaimTexts.empty(row.getReferenceToken()));
            if (row.getUpdateTime() != null) {
                item.setUpdateTime(TIME.format(row.getUpdateTime()));
            }
            String follow = "追问 #" + row.getId();
            item.setFollowText(follow);
            item.setFollowScheme(followScheme(follow));
            items.add(item);
        }
        return items;
    }

    private String statusLabel(String status) {
        return switch (ClaimTexts.empty(status)) {
            case ClaimCase.COLLECTING -> "收集中";
            case ClaimCase.RECOMMENDED -> "已出建议";
            case ClaimCase.INTERRUPTED -> "已中断";
            case ClaimCase.CLOSED -> "已结束";
            default -> ClaimTexts.empty(status);
        };
    }

    private String robotCode() {
        ClaimRobot robot = robotMapper.selectById(1L);
        if (robot == null) {
            return "";
        }
        return ClaimTexts.empty(robot.getRobotCode());
    }

    private String followScheme(String followText) {
        String code = robotCode();
        String content = URLEncoder.encode(followText, StandardCharsets.UTF_8);
        if (!code.isBlank()) {
            return "dingtalk://dingtalkclient/action/jump_to_robot_chat?robotCode="
                    + URLEncoder.encode(code, StandardCharsets.UTF_8)
                    + "&content=" + content;
        }
        return "dtmd://dingtalkclient/sendMessage?content=" + content;
    }

    public String siteBase() {
        String base = ClaimTexts.empty(claimProperties.getPublicBaseUrl());
        while (base.endsWith("/")) {
            base = base.substring(0, base.length() - 1);
        }
        return base;
    }

    /**
     * 快捷入口先进「钉钉应用配置」H5 微应用容器，链接带钉钉动参，页面内再 JSAPI 免登。
     * corpid / 页面 corpId 使用 $CORPID$，由钉钉在点击时替换成当前企业。
     */
    public String quickEntrancePcUrl() {
        return openAppEntranceUrl("slide_panel");
    }

    public String quickEntranceMobileUrl() {
        return openAppEntranceUrl("slide_panel");
    }

    private String openAppEntranceUrl(String containerType) {
        DingTalkAppService.Stored app = dingTalkAppService.storedApp();
        // 业务页带 corpId 动参，免登 JSAPI 优先读链接上的企业上下文
        String page = siteBase() + "/claim/mine?corpId=$CORPID$&ddfrom=claim-mine";
        if (app == null || !StringUtils.hasText(app.agentId())) {
            return "dingtalk://dingtalkclient/page/link?url="
                    + encodeKeepDingPlaceholders(page)
                    + "&pc_slide=true";
        }
        StringBuilder link = new StringBuilder("dingtalk://dingtalkclient/action/openapp");
        link.append("?corpid=$CORPID$");
        link.append("&container_type=").append(URLEncoder.encode(containerType, StandardCharsets.UTF_8));
        link.append("&app_id=0_").append(URLEncoder.encode(app.agentId().trim(), StandardCharsets.UTF_8));
        link.append("&redirect_type=jump");
        link.append("&redirect_url=").append(encodeKeepDingPlaceholders(page));
        if ("slide_panel".equals(containerType)) {
            // PC 侧栏宽度；需整体 encode
            link.append("&slide_panel_option=")
                    .append(URLEncoder.encode("{\"width\":480,\"showAppPage\":true}", StandardCharsets.UTF_8));
        }
        return link.toString();
    }

    /** URLEncode 后保留钉钉动参字面量，否则 $CORPID$ 会被编成 %24 导致无法替换。 */
    private static String encodeKeepDingPlaceholders(String raw) {
        String encoded = URLEncoder.encode(raw, StandardCharsets.UTF_8);
        return encoded
                .replace("%24CORPID%24", "$CORPID$")
                .replace("%24ENCCID%24", "$ENCCID$")
                .replace("%24DOUBLE_ENCCID%24", "$DOUBLE_ENCCID$");
    }

    private String oauthUrl(String clientId, String redirect) {
        if (!StringUtils.hasText(clientId) || !StringUtils.hasText(redirect)) {
            return "";
        }
        // 不带 prompt=consent，避免弹出「此账号已在使用，可直接登录小巴依」授权页
        return "https://login.dingtalk.com/oauth2/auth?client_id="
                + URLEncoder.encode(clientId, StandardCharsets.UTF_8)
                + "&response_type=code&scope=openid&state=claim-mine&redirect_uri="
                + URLEncoder.encode(redirect, StandardCharsets.UTF_8);
    }

    private String normalizeUrl(String pageUrl) {
        String url = ClaimTexts.empty(pageUrl).trim();
        int hash = url.indexOf('#');
        if (hash >= 0) {
            url = url.substring(0, hash);
        }
        return url;
    }

    private String jsapiTicket(DingTalkAppService.Stored app) {
        if (!jsapiTicket.isBlank() && System.currentTimeMillis() < jsapiTicketUntil) {
            return jsapiTicket;
        }
        try {
            String accessToken = dingTalkAuthService.requireAppAccessToken();
            HttpRequest request = HttpRequest.newBuilder(URI.create(
                            "https://oapi.dingtalk.com/get_jsapi_ticket?access_token="
                                    + URLEncoder.encode(accessToken, StandardCharsets.UTF_8)))
                    .timeout(Duration.ofSeconds(15))
                    .GET()
                    .build();
            HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            JsonNode json = objectMapper.readTree(response.body() == null ? "{}" : response.body());
            if (json.path("errcode").asInt(0) != 0) {
                throw new BusinessException("获取 jsapi_ticket 失败：" + json.path("errmsg").asText("未知错误"));
            }
            jsapiTicket = json.path("ticket").asText("");
            long expire = Math.max(60, json.path("expires_in").asLong(7200) - 120);
            jsapiTicketUntil = System.currentTimeMillis() + expire * 1000;
            if (jsapiTicket.isBlank()) {
                throw new BusinessException("获取 jsapi_ticket 失败：空票据");
            }
            return jsapiTicket;
        } catch (BusinessException ex) {
            throw ex;
        } catch (Exception ex) {
            throw new BusinessException("获取 jsapi_ticket 失败：" + ex.getMessage());
        }
    }

    private String sign(String ticket, String nonce, String timeStamp, String url) {
        String plain = "jsapi_ticket=" + ticket
                + "&noncestr=" + nonce
                + "&timestamp=" + timeStamp
                + "&url=" + url;
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-1");
            byte[] bytes = digest.digest(plain.getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder();
            for (byte value : bytes) {
                String part = Integer.toHexString(value & 0xff);
                if (part.length() == 1) {
                    hex.append('0');
                }
                hex.append(part);
            }
            return hex.toString();
        } catch (Exception ex) {
            throw new BusinessException("JSAPI 签名失败：" + ex.getMessage());
        }
    }
}
