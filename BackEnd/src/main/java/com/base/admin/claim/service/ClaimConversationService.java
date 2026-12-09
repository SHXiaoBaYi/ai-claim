package com.base.admin.claim.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.base.admin.claim.domain.ClaimAdviceDecision;
import com.base.admin.claim.domain.ClaimCase;
import com.base.admin.claim.domain.ClaimEvidence;
import com.base.admin.claim.domain.ClaimHistoryCase;
import com.base.admin.claim.domain.ClaimMessage;
import com.base.admin.claim.domain.ClaimSopNode;
import com.base.admin.claim.mapper.ClaimAdviceDecisionMapper;
import com.base.admin.claim.mapper.ClaimCaseMapper;
import com.base.admin.claim.mapper.ClaimEvidenceMapper;
import com.base.admin.claim.mapper.ClaimHistoryCaseMapper;
import com.base.admin.claim.mapper.ClaimMessageMapper;
import com.base.admin.claim.ClaimPaths;
import com.base.admin.claim.ClaimProperties;
import com.base.admin.claim.support.ClaimAdvicePolish;
import com.base.admin.claim.support.ClaimConsumerLaw;
import com.base.admin.claim.support.ClaimProductGroup;
import com.base.admin.claim.support.ClaimSymptomCategory;
import com.base.admin.claim.support.ClaimTexts;
import com.base.admin.exception.BusinessException;
import com.base.admin.service.AiChatService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@Slf4j
@Service
@RequiredArgsConstructor
public class ClaimConversationService {

    private final ClaimCaseMapper caseMapper;
    private final ClaimAdviceDecisionMapper decisionMapper;
    private final ClaimMessageMapper messageMapper;
    private final ClaimEvidenceMapper evidenceMapper;
    private final ClaimHistoryCaseMapper historyMapper;
    private final ClaimSopService sopService;
    private final ClaimFileStorage fileStorage;
    private final ClaimPhenomenonNli phenomenonNli;
    private final ClaimProperties claimProperties;
    private final ClaimPaths paths;
    private final ClaimLawService lawService;
    private final AiChatService aiChatService;
    private final ObjectMapper objectMapper;
    private final ThreadLocal<List<ClaimAction>> pendingActions = new ThreadLocal<>();
    private final ThreadLocal<String> revisionNote = new ThreadLocal<>();
    private static final String ADVICE_REVISE = "adviceRevise";
    private static final String ADVICE_CHAT_HINT = "要改这条综合建议，直接在这个聊天里说改哪里。";

    public interface ClaimPace {
        void startWaiting();

        void stopWaiting();
    }

    public record ClaimAction(String title, String url) {
    }

    @lombok.Data
    public static class RefMark {
        private long id;
        private double score;
        private String kind;
        private String source;
    }

    public List<ClaimAction> takeActions() {
        List<ClaimAction> actions = pendingActions.get();
        pendingActions.remove();
        return actions == null ? List.of() : actions;
    }

    public record ClaimFile(String kind, String fileName, byte[] bytes, String error) {
    }

    public record ClaimInbound(String conversationId, String conversationType, String senderId, String senderName,
                               String text, String msgType, List<ClaimFile> files, String sessionWebhook) {
    }

    @Transactional
    public String handle(ClaimInbound inbound) {
        return handle(inbound, null);
    }

    @Transactional
    public String handle(ClaimInbound inbound, ClaimPace pace) {
        pendingActions.remove();
        revisionNote.remove();
        if ("2".equals(inbound.conversationType())) {
            return "请在和理赔机器人的单聊里发送投诉，不要发在群里。";
        }
        String conversationId = ClaimTexts.empty(inbound.conversationId());
        if (conversationId.isBlank()) {
            return "没有拿到会话，请再发一次。";
        }
        synchronized (conversationId.intern()) {
            try {
                return handleLocked(inbound, conversationId, pace);
            } catch (RuntimeException ex) {
                pendingActions.remove();
                throw ex;
            } finally {
                revisionNote.remove();
            }
        }
    }

    @Transactional
    public ClaimCase recommendAgain(Long caseId) {
        revisionNote.remove();
        ClaimCase claim = caseMapper.selectById(caseId);
        if (claim == null) {
            return null;
        }
        String reply = finish(claim, null);
        pendingActions.remove();
        saveMessage(claim.getId(), "bot", "text", reply);
        return caseMapper.selectById(caseId);
    }

    /** 钉钉里发出的综合建议末尾带一句：要改就在聊天里说。 */
    public String adviceChatReply(String suggestion) {
        String text = ClaimTexts.empty(suggestion).trim();
        if (text.contains(ADVICE_CHAT_HINT)) {
            return text;
        }
        return text + "\n\n" + ADVICE_CHAT_HINT;
    }

    /**
     * 历史档案 H5「继续追问」：不依赖 jump_to_robot_chat（PC 常打不开），
     * 按 senderId 载入选中档案，后续未新开投诉前改动都落在这份档案。
     */
    @Transactional
    public String followFromMine(String senderId, Long caseId) {
        pendingActions.remove();
        revisionNote.remove();
        if (ClaimTexts.blank(senderId) || caseId == null) {
            throw new BusinessException("缺少档案或钉钉账号，无法继续追问");
        }
        ClaimCase target = caseMapper.selectById(caseId);
        if (target == null || !ownsCase(target, "", senderId)) {
            throw new BusinessException("没有找到档案 #" + caseId + "，或不属于当前账号");
        }
        String conversationId = ClaimTexts.empty(target.getConversationId());
        if (conversationId.isBlank()) {
            conversationId = "sender:" + senderId.trim();
            target.setConversationId(conversationId);
            caseMapper.updateById(target);
        }
        String follow = "追问 #" + caseId;
        ClaimInbound inbound = new ClaimInbound(
                conversationId,
                "1",
                senderId.trim(),
                ClaimTexts.empty(target.getSenderName()),
                follow,
                "text",
                List.of(),
                ClaimTexts.empty(target.getSessionWebhook()));
        synchronized (conversationId.intern()) {
            try {
                return followArchive(inbound, conversationId, caseId, follow, null);
            } finally {
                revisionNote.remove();
            }
        }
    }

    private String handleLocked(ClaimInbound inbound, String conversationId, ClaimPace pace) {
        String text = ClaimTexts.empty(inbound.text());
        if (ClaimTexts.isHistoryListPhrase(text)) {
            return replyMyArchives(inbound, conversationId, text);
        }
        Long followId = ClaimTexts.parseFollowCaseId(text);
        if (followId != null) {
            return followArchive(inbound, conversationId, followId, text, pace);
        }
        ClaimCase claim = current(conversationId);
        ClaimCase advised = latestRecommended(conversationId);
        boolean hasAdvice = advised != null && !ClaimTexts.blank(advised.getRecommendation());
        if (ClaimTexts.isAbortPhrase(text)) {
            return abort(inbound, conversationId, text);
        }
        if (claim != null || hasAdvice) {
            TurnIntent intent = classifyTurn(text, claim, hasAdvice ? advised : null);
            if (intent == TurnIntent.ABORT) {
                return abort(inbound, conversationId, text);
            }
            if (intent == TurnIntent.NEW) {
                if (claim != null) {
                    claim.setStatus(ClaimCase.INTERRUPTED);
                    claim.setPendingSlot("");
                    caseMapper.updateById(claim);
                    claim = null;
                }
                clearAdviceRevise(conversationId);
            } else if (claim == null) {
                String reply = continueAdviceChat(inbound, conversationId, text, pace, intent);
                attachSessionButtons(advised, adviceLinkButtons(advised));
                return reply;
            }
        }
        boolean created = false;
        if (claim == null || ClaimCase.RECOMMENDED.equals(claim.getStatus()) || ClaimCase.INTERRUPTED.equals(claim.getStatus())
                || ClaimCase.CLOSED.equals(claim.getStatus())) {
            claim = create(inbound, conversationId);
            created = true;
        }
        List<String> saved = saveFiles(claim.getId(), inbound.files());
        String userText = text;
        if (userText.isBlank() && !saved.isEmpty()) {
            userText = "已发送证据：" + String.join("、", saved);
        }
        if (!userText.isBlank()) {
            saveMessage(claim.getId(), "user", inbound.msgType() == null ? "text" : inbound.msgType(), userText);
        }
        if (!ClaimTexts.blank(inbound.senderName())) {
            claim.setSenderName(inbound.senderName());
        }
        if (!ClaimTexts.blank(inbound.sessionWebhook())) {
            claim.setSessionWebhook(ClaimTexts.clip(inbound.sessionWebhook(), 1000));
        }
        applyFacts(claim, userText, !saved.isEmpty());
        fillCategory(claim);
        rememberClassification(claim);
        if (created && saved.isEmpty() && !hasClaimFact(claim)) {
            discard(claim.getId());
            return openingWithHistoryHint(conversationId, inbound.senderId());
        }
        String reply;
        if (ready(claim)) {
            reply = adviceChatReply(finish(claim, pace));
        } else {
            String packed = nextQuestion(claim);
            claim.setPendingSlot(packed == null ? "" : pendingOf(packed));
            caseMapper.updateById(claim);
            String question = packed == null ? "请再补充一点投诉信息。" : packed.substring(packed.indexOf('|') + 1);
            reply = collectedLine(claim) + question;
            attachSessionButtons(claim, List.of());
        }
        reply = appendFileErrors(reply, inbound.files());
        saveMessage(claim.getId(), "bot", "text", reply);
        return reply;
    }

    private String abort(ClaimInbound inbound, String conversationId, String text) {
        boolean explicitClose = ClaimTexts.empty(text).replaceAll("\\s+", "").contains("结束本单")
                || ClaimTexts.empty(text).replaceAll("\\s+", "").contains("关闭本单");
        ClaimCase claim = current(conversationId);
        if (claim == null) {
            ClaimCase advised = latestRecommended(conversationId);
            if (advised != null) {
                if (!text.isBlank()) {
                    saveMessage(advised.getId(), "user", inbound.msgType() == null ? "text" : inbound.msgType(), text);
                }
                advised.setStatus(explicitClose ? ClaimCase.CLOSED : ClaimCase.INTERRUPTED);
                advised.setPendingSlot("");
                caseMapper.updateById(advised);
                String reply = explicitClose
                        ? "本单已结束。要录新的一单，直接发投诉内容；要看过往档案，回复「我的档案」。"
                        : "这张投诉先停在这里。还要改建议就直接说；要录新的一单，直接发投诉内容。";
                saveMessage(advised.getId(), "bot", "text", reply);
                return reply;
            }
            return "当前没有进行中的投诉。要记录时，直接发投诉内容；要看过往档案，回复「我的档案」。";
        }
        if (!text.isBlank()) {
            saveMessage(claim.getId(), "user", inbound.msgType() == null ? "text" : inbound.msgType(), text);
        }
        saveFiles(claim.getId(), inbound.files());
        rememberClassification(claim);
        claim.setStatus(explicitClose ? ClaimCase.CLOSED : ClaimCase.INTERRUPTED);
        claim.setPendingSlot("");
        caseMapper.updateById(claim);
        String reply = explicitClose
                ? "本单已结束，不再继续追问。要录新的一单，直接发投诉内容；要看过往档案，回复「我的档案」。"
                : "这张投诉已中断，不再继续追问。需要重新记录时，直接发投诉内容，或回复「新投诉」。";
        saveMessage(claim.getId(), "bot", "text", reply);
        return reply;
    }

    /** 钉钉单聊不能开侧边栏：过往档案以会话消息列表发出，点按钮等于发「追问 #id」。 */
    private String replyMyArchives(ClaimInbound inbound, String conversationId, String text) {
        List<ClaimCase> rows = listMyArchives(conversationId, inbound.senderId(), 8);
        if (!text.isBlank() && !rows.isEmpty()) {
            saveMessage(rows.get(0).getId(), "user", inbound.msgType() == null ? "text" : inbound.msgType(), text);
        }
        if (rows.isEmpty()) {
            String empty = "还没有跟这个理赔机器人留下的档案。往上翻本会话也能看到聊天记录；要录入就直接发投诉内容。";
            return empty;
        }
        StringBuilder reply = new StringBuilder();
        reply.append("这是你跟理赔机器人聊过的最近档案（钉钉单聊不能开侧边栏，只能在会话里列出）。");
        reply.append("往上翻本会话也能看到完整聊天记录。点下方按钮可追问该单，或回复「追问 #档案号」。\n");
        List<ClaimAction> buttons = new ArrayList<>();
        int index = 1;
        for (ClaimCase row : rows) {
            reply.append(index++).append(". #").append(row.getId())
                    .append(" ").append(statusLabel(row.getStatus()))
                    .append(" · ").append(ClaimTexts.blank(row.getCustomerName()) ? "顾客未填" : row.getCustomerName())
                    .append(" · ").append(ClaimTexts.blank(row.getProductName()) ? "产品未填" : ClaimTexts.clip(row.getProductName(), 20))
                    .append(" · ").append(ClaimTexts.blank(row.getSymptom()) ? "现象未填" : ClaimTexts.clip(row.getSymptom(), 24))
                    .append('\n');
            if (buttons.size() < 5 && canFollow(row)) {
                buttons.add(new ClaimAction("追问 #" + row.getId(), ClaimTexts.dtmdMessage("追问 #" + row.getId())));
            }
        }
        ClaimCase active = current(conversationId);
        if (active == null) {
            active = latestRecommended(conversationId);
        }
        attachSessionButtons(active, buttons);
        saveMessage(rows.get(0).getId(), "bot", "text", reply.toString().trim());
        return reply.toString().trim();
    }

    /**
     * 历史档案「继续追问」：把选中档案绑到当前会话。
     * 资料没收齐 → 载入已记内容并继续追问缺项；
     * 已出过建议 → 按这份档案重新出一份建议；
     * 之后在未新开投诉前，改动都落在这份档案上。
     */
    private String followArchive(ClaimInbound inbound, String conversationId, Long caseId, String text, ClaimPace pace) {
        ClaimCase target = caseMapper.selectById(caseId);
        if (target == null || !ownsCase(target, conversationId, inbound.senderId())) {
            return "没有找到档案 #" + caseId + "，或它不属于当前会话。回复「我的档案」查看列表。";
        }
        ClaimCase collecting = current(conversationId);
        if (collecting != null && !collecting.getId().equals(target.getId())) {
            collecting.setStatus(ClaimCase.INTERRUPTED);
            collecting.setPendingSlot("");
            caseMapper.updateById(collecting);
        }
        if (!text.isBlank()) {
            saveMessage(target.getId(), "user", inbound.msgType() == null ? "text" : inbound.msgType(), text);
        }
        if (!ClaimTexts.blank(conversationId)) {
            target.setConversationId(conversationId);
        }
        if (!ClaimTexts.blank(inbound.senderId())) {
            target.setSenderId(inbound.senderId());
        }
        if (!ClaimTexts.blank(inbound.senderName())) {
            target.setSenderName(inbound.senderName());
        }
        if (!ClaimTexts.blank(inbound.sessionWebhook())) {
            target.setSessionWebhook(ClaimTexts.clip(inbound.sessionWebhook(), 1000));
        }

        String packed = nextQuestion(target);
        if (packed != null) {
            target.setStatus(ClaimCase.COLLECTING);
            target.setPendingSlot(pendingOf(packed));
            caseMapper.updateById(target);
            String question = packed.substring(packed.indexOf('|') + 1);
            String reply = "已载入档案 #" + target.getId() + "，资料还没收齐，请继续补充。\n"
                    + collectedLine(target)
                    + question;
            attachSessionButtons(target, List.of());
            saveMessage(target.getId(), "bot", "text", reply);
            return reply;
        }

        // 资料已齐：有旧建议则重出，没有则直接出一份；本单成为当前可改建议的档案
        boolean hadAdvice = !ClaimTexts.blank(target.getRecommendation());
        if (hadAdvice) {
            rejectCurrentAdvice(target);
            revisionNote.set("用户从历史档案重新打开本单，请按当前档案资料重新出一份综合建议。");
        }
        String suggestion = finish(target, pace);
        String reply = "已载入档案 #" + target.getId() + "，资料齐全，"
                + (hadAdvice ? "已按这份档案重新出综合建议。" : "已按这份档案给出综合建议。")
                + "之后在本会话里改建议，都会落在这份档案上；要录新投诉请直接发新内容或回复「新投诉」。\n\n"
                + adviceChatReply(suggestion);
        saveMessage(target.getId(), "bot", "text", reply);
        return reply;
    }

    private List<ClaimCase> listMyArchives(String conversationId, String senderId, int limit) {
        int size = Math.max(1, Math.min(limit, 20));
        List<ClaimCase> rows = caseMapper.selectList(new LambdaQueryWrapper<ClaimCase>()
                .eq(ClaimCase::getConversationId, conversationId)
                .orderByDesc(ClaimCase::getId)
                .last("limit " + size));
        if (!rows.isEmpty() || ClaimTexts.blank(senderId)) {
            return rows;
        }
        return caseMapper.selectList(new LambdaQueryWrapper<ClaimCase>()
                .eq(ClaimCase::getSenderId, senderId)
                .orderByDesc(ClaimCase::getId)
                .last("limit " + size));
    }

    private boolean ownsCase(ClaimCase claim, String conversationId, String senderId) {
        if (claim == null) {
            return false;
        }
        if (!ClaimTexts.blank(conversationId) && conversationId.equals(ClaimTexts.empty(claim.getConversationId()))) {
            return true;
        }
        return !ClaimTexts.blank(senderId) && senderId.equals(ClaimTexts.empty(claim.getSenderId()));
    }

    private boolean canFollow(ClaimCase claim) {
        if (claim == null || claim.getId() == null) {
            return false;
        }
        String status = ClaimTexts.empty(claim.getStatus());
        return ClaimCase.COLLECTING.equals(status)
                || ClaimCase.RECOMMENDED.equals(status)
                || ClaimCase.INTERRUPTED.equals(status)
                || ClaimCase.CLOSED.equals(status);
    }

    private String statusLabel(String status) {
        return switch (ClaimTexts.empty(status)) {
            case ClaimCase.COLLECTING -> "收集中";
            case ClaimCase.RECOMMENDED -> "已出建议";
            case ClaimCase.INTERRUPTED -> "已中断";
            case ClaimCase.CLOSED -> "已结束";
            default -> status;
        };
    }

    private String openingWithHistoryHint(String conversationId, String senderId) {
        List<ClaimCase> rows = listMyArchives(conversationId, senderId, 1);
        String base = openingScript();
        pendingActions.set(List.of(new ClaimAction("我的档案", ClaimTexts.dtmdMessage("我的档案"))));
        if (rows.isEmpty()) {
            return base + "\n要看过往档案，点「我的档案」或直接回复这四个字。";
        }
        return base + "\n你之前跟机器人聊过档案，点「我的档案」可在本会话里列出（钉钉单聊不能开侧边栏）。";
    }

    /** 会话内结束按钮：dtmd 回传「结束本单」，不点则状态不变。 */
    private ClaimAction closeButton() {
        return new ClaimAction("结束本单", ClaimTexts.dtmdMessage("结束本单"));
    }

    private void attachCloseButton(ClaimCase claim) {
        attachSessionButtons(claim, List.of());
    }

    private void attachSessionButtons(ClaimCase claim, List<ClaimAction> extra) {
        List<ClaimAction> actions = new ArrayList<>();
        List<ClaimAction> existing = pendingActions.get();
        if (existing != null) {
            actions.addAll(existing);
        }
        if (extra != null) {
            for (ClaimAction action : extra) {
                if (action == null || ClaimTexts.blank(action.url())) {
                    continue;
                }
                boolean dup = actions.stream().anyMatch(item -> action.title().equals(item.title()));
                if (!dup) {
                    actions.add(action);
                }
            }
        }
        if (claim != null && (ClaimCase.COLLECTING.equals(claim.getStatus())
                || ClaimCase.RECOMMENDED.equals(claim.getStatus()))) {
            boolean hasClose = actions.stream().anyMatch(item -> "结束本单".equals(item.title()));
            if (!hasClose) {
                actions.add(closeButton());
            }
        }
        if (!actions.isEmpty()) {
            pendingActions.set(actions);
        }
    }

    private List<ClaimAction> adviceLinkButtons(ClaimCase claim) {
        List<ClaimAction> buttons = new ArrayList<>();
        String base = publicBase();
        if (base.isBlank() || claim == null || ClaimTexts.blank(claim.getReferenceToken())) {
            return buttons;
        }
        String page = base + "/claim/advice/" + claim.getReferenceToken();
        if (!ClaimTexts.blank(claim.getReferenceView())) {
            buttons.add(new ClaimAction("查看参照", base + "/claim/refs/" + claim.getReferenceToken()));
        }
        buttons.add(new ClaimAction("查看消协法", page + "/law"));
        return buttons;
    }

    /**
     * 模型已经判定这句话还在说当前综合建议。
     * 只表达要改、没说改法时追问；说了改法或要求再出一版，就按这句话重出。
     */
    private String continueAdviceChat(ClaimInbound inbound, String conversationId, String text, ClaimPace pace, TurnIntent intent) {
        ClaimCase advised = latestRecommended(conversationId);
        if (advised == null || ClaimTexts.blank(advised.getRecommendation())) {
            return null;
        }
        List<String> saved = saveFiles(advised.getId(), inbound.files());
        String userText = text;
        if (userText.isBlank() && !saved.isEmpty()) {
            userText = "已发送证据：" + String.join("、", saved);
        }
        if (!userText.isBlank()) {
            saveMessage(advised.getId(), "user", inbound.msgType() == null ? "text" : inbound.msgType(), userText);
        }
        if (!ClaimTexts.blank(inbound.senderName())) {
            advised.setSenderName(inbound.senderName());
        }
        if (!ClaimTexts.blank(inbound.sessionWebhook())) {
            advised.setSessionWebhook(ClaimTexts.clip(inbound.sessionWebhook(), 1000));
        }
        if (intent == TurnIntent.ASK || text.isBlank()) {
            advised.setPendingSlot(ADVICE_REVISE);
            caseMapper.updateById(advised);
            String reply = text.isBlank()
                    ? "照片先记下了。这条综合建议要改哪里，直接用文字说。"
                    : "这条综合建议要改哪里？直接说，例如方案改成补发、话术不要写十倍，或再给一条建议。";
            reply = appendFileErrors(reply, inbound.files());
            saveMessage(advised.getId(), "bot", "text", reply);
            return reply;
        }
        if (intent == TurnIntent.FOLLOW) {
            String reply = adviceChatReply(applyUserPlan(advised, text));
            reply = appendFileErrors(reply, inbound.files());
            saveMessage(advised.getId(), "bot", "text", reply);
            return reply;
        }
        rejectCurrentAdvice(advised);
        revisionNote.set(text);
        String reply = adviceChatReply(finish(advised, pace));
        reply = appendFileErrors(reply, inbound.files());
        saveMessage(advised.getId(), "bot", "text", reply);
        return reply;
    }

    private void clearAdviceRevise(String conversationId) {
        ClaimCase advised = latestRecommended(conversationId);
        if (advised == null || !ADVICE_REVISE.equals(ClaimTexts.empty(advised.getPendingSlot()))) {
            return;
        }
        advised.setPendingSlot("");
        caseMapper.updateById(advised);
    }

    private enum TurnIntent {
        CONTINUE, REVISE, ASK, FOLLOW, NEW, ABORT
    }

    /** 先看这句话的意图，再决定继续当前投诉、改综合建议，还是另开一单。 */
    private TurnIntent classifyTurn(String text, ClaimCase collecting, ClaimCase advised) {
        boolean hasAdvice = advised != null && !ClaimTexts.blank(advised.getRecommendation());
        if (ClaimTexts.blank(text)) {
            return collecting != null ? TurnIntent.CONTINUE : TurnIntent.ASK;
        }
        if (ClaimTexts.isAbortPhrase(text)) {
            return TurnIntent.ABORT;
        }
        if (!aiChatService.isEnabled()) {
            return fallbackIntent(text, collecting, advised);
        }
        String system = """
                你是理赔对话的意图分类器。只判断用户这一句话想做什么。
                不要回答投诉，不要写建议。只输出一个英文词：
                CONTINUE 还在补充正在录入的这张投诉，或在回答机器人刚才的追问。
                REVISE 不满意当前建议，或要求重出、再给一条，但没有拿出要照做的处理方案。
                FOLLOW 不满意当前处理方案，并且已经给出自己的处理方案，要求就按这个方案来。例如「方案改成补发两斤」「就按退款200」「按我的方案：补偿100元」。
                ASK 想改当前综合建议，但没说改哪里，例如只说不满意、改一下。
                NEW 要另开一笔新投诉，说的是另一单或另一位顾客，或明确要重新录一单。
                ABORT 要停掉当前这张投诉，不再继续。
                「重新再给一条建议」「重新在给一条建议」「再出一版」是 REVISE，不是 NEW，也不是 FOLLOW。
                用户已经说清补发、退款、赔偿、换货或金额，并要求按这个处理的，是 FOLLOW，不是 REVISE。
                没有正在录入的投诉时，不要输出 CONTINUE。
                正在录入时，回答电话、姓名、门店、产品、现象、诉求的，输出 CONTINUE，不要输出 NEW。
                已经出过综合建议时，用户又发来带「购买人/收件人/购买店铺/购买产品/反馈点」等字段的整单投诉，
                或换了另一位顾客姓名/电话，一律 NEW，不要输出 REVISE 或 ASK。
                """;
        StringBuilder user = new StringBuilder();
        if (collecting == null) {
            user.append("正在录入：无\n");
        } else {
            user.append("正在录入：").append(snapshot(collecting)).append('\n');
            user.append("正在追问：").append(ClaimTexts.empty(collecting.getPendingSlot())).append('\n');
        }
        if (!hasAdvice) {
            user.append("已出综合建议：无\n");
        } else {
            user.append("已出综合建议：").append(ClaimTexts.clip(advised.getRecommendation(), 400)).append('\n');
        }
        user.append("用户这句话：").append(text);
        try {
            String answer = aiChatService.chat(system, user.toString(), null, 0.0);
            TurnIntent intent = parseIntent(answer);
            if (intent == null) {
                log.warn("意图识别没有给出可用结果: {}", ClaimTexts.clip(answer, 80));
                return fallbackIntent(text, collecting, advised);
            }
            if (collecting == null && intent == TurnIntent.CONTINUE && hasAdvice) {
                intent = TurnIntent.REVISE;
            }
            if (!hasAdvice && (intent == TurnIntent.REVISE || intent == TurnIntent.ASK || intent == TurnIntent.FOLLOW)) {
                intent = collecting != null ? TurnIntent.CONTINUE : TurnIntent.NEW;
            }
            if (shouldOpenNewComplaint(text, collecting, advised, intent)) {
                intent = TurnIntent.NEW;
            }
            log.info("理赔意图 {} : {}", intent, ClaimTexts.clip(text, 80));
            return intent;
        } catch (Exception ex) {
            log.warn("意图识别失败: {}", ex.getMessage());
            return fallbackIntent(text, collecting, advised);
        }
    }

    private TurnIntent parseIntent(String answer) {
        String raw = ClaimTexts.empty(answer).toUpperCase(java.util.Locale.ROOT).replaceAll("[^A-Z]", " ").trim();
        if (raw.isEmpty()) {
            return null;
        }
        String token = raw.split("\\s+")[0];
        return switch (token) {
            case "CONTINUE" -> TurnIntent.CONTINUE;
            case "REVISE" -> TurnIntent.REVISE;
            case "ASK" -> TurnIntent.ASK;
            case "FOLLOW" -> TurnIntent.FOLLOW;
            case "NEW" -> TurnIntent.NEW;
            case "ABORT" -> TurnIntent.ABORT;
            default -> null;
        };
    }

    /** 模型不可用时才用说法兜底，避免把「再给一条建议」开成新投诉。 */
    private TurnIntent fallbackIntent(String text, ClaimCase collecting, ClaimCase advised) {
        if (ClaimTexts.isAbortPhrase(text)) {
            return TurnIntent.ABORT;
        }
        boolean hasAdvice = advised != null && !ClaimTexts.blank(advised.getRecommendation());
        if (text.contains("新投诉") || text.contains("新的投诉") || text.contains("再录一单")) {
            return TurnIntent.NEW;
        }
        if (shouldOpenNewComplaint(text, collecting, advised, null)) {
            return TurnIntent.NEW;
        }
        if (hasAdvice && ClaimTexts.isUserPlan(text)) {
            return TurnIntent.FOLLOW;
        }
        if (hasAdvice && ClaimTexts.isAdviceRevision(text)) {
            return ClaimTexts.isBareAdviceRevision(text) ? TurnIntent.ASK : TurnIntent.REVISE;
        }
        if (collecting != null) {
            return TurnIntent.CONTINUE;
        }
        if (hasAdvice) {
            return TurnIntent.ASK;
        }
        return TurnIntent.NEW;
    }

    /**
     * 已有建议时，整单新投诉或另一位顾客不能再挂到旧档案上改建议。
     * 明确说改方案/重出时仍走 REVISE/ASK/FOLLOW。
     */
    private boolean shouldOpenNewComplaint(String text, ClaimCase collecting, ClaimCase advised, TurnIntent intent) {
        if (collecting != null || advised == null || ClaimTexts.blank(advised.getRecommendation())) {
            return false;
        }
        if (intent == TurnIntent.ABORT || intent == TurnIntent.NEW) {
            return false;
        }
        if (ClaimTexts.isAdviceRevision(text) || ClaimTexts.isUserPlan(text) || ClaimTexts.isAbortPhrase(text)) {
            return false;
        }
        if (ClaimTexts.looksLikeNewComplaint(text)) {
            return true;
        }
        return ClaimTexts.isDifferentComplaintParty(text, advised.getCustomerName(), advised.getCustomerPhone());
    }

    private void rejectCurrentAdvice(ClaimCase claim) {
        ClaimAdviceDecision row = new ClaimAdviceDecision();
        row.setCaseId(claim.getId());
        row.setDecision(ClaimAdviceDecision.REDO);
        row.setOriginalAdvice(ClaimTexts.empty(claim.getRecommendation()));
        row.setFinalAdvice("");
        row.setSymptomCategory(ClaimTexts.empty(claim.getSymptomCategory()));
        row.setProductGroup(ClaimTexts.empty(claim.getProductGroup()));
        String name = ClaimTexts.empty(claim.getSenderName());
        row.setDeciderName(ClaimTexts.clip(name.isBlank() ? "人工" : name, 64));
        decisionMapper.insert(row);
        claim.setAdviceDecision(ClaimAdviceDecision.REDO);
        claim.setPendingSlot("");
    }

    /** 用户已经给出处理方案。具体方案按他的原意写，不再用历史和 SOP 另出一套。 */
    private String applyUserPlan(ClaimCase claim, String userPlan) {
        String previous = ClaimTexts.empty(claim.getRecommendation());
        String next = rewriteWithUserPlan(previous, userPlan);
        ClaimAdviceDecision row = new ClaimAdviceDecision();
        row.setCaseId(claim.getId());
        row.setDecision(ClaimAdviceDecision.PARTIAL);
        row.setOriginalAdvice(previous);
        row.setFinalAdvice(next);
        row.setSymptomCategory(ClaimTexts.empty(claim.getSymptomCategory()));
        row.setProductGroup(ClaimTexts.empty(claim.getProductGroup()));
        String name = ClaimTexts.empty(claim.getSenderName());
        row.setDeciderName(ClaimTexts.clip(name.isBlank() ? "人工" : name, 64));
        decisionMapper.insert(row);
        claim.setAdviceDecision(ClaimAdviceDecision.PARTIAL);
        claim.setRecommendation(next);
        claim.setPendingSlot("");
        claim.setStatus(ClaimCase.RECOMMENDED);
        caseMapper.updateById(claim);
        pendingActions.set(adviceButtons(claim));
        return next;
    }

    private String rewriteWithUserPlan(String current, String userPlan) {
        String nature = adviceSection(current, "事件性质");
        String actions = adviceSection(current, "行动步骤");
        String locked = ClaimTexts.clip(ClaimTexts.empty(userPlan).trim(), 500);
        String fallbackScript = "您好，非常抱歉给您带来不便。我们按这个方案给您处理：" + locked;
        String fallback = advice(blankSection(nature, "按当前投诉定性。"),
                blankSection(actions, "按当前投诉继续核实。"),
                locked,
                fallbackScript);
        if (!aiChatService.isEnabled() || locked.isBlank()) {
            return fallback;
        }
        String system = """
                你只把用户指定的处理方案写进综合建议。以「综合建议：」开头，后面只写这四行：
                1. 事件性质
                2. 行动步骤
                3. 具体方案
                4. 给顾客的参考话术
                具体方案必须按用户的处理方案写。赔偿方式、数量、金额、补发、退款、换货都保持用户原意，不得改成历史案例、SOP 或另一套方案。
                事件性质和行动步骤沿用当前建议；只有和用户方案冲突时才改衔接，不要另换定性。
                参考话术按用户的处理方案写给顾客，不要偷偷改回别的处理。用中文，不要输出 JSON。
                """;
        try {
            String answer = aiChatService.chat(system,
                    "当前综合建议：\n" + current + "\n\n用户指定的处理方案：\n" + locked, null, 0.1);
            String text = ClaimTexts.empty(answer).trim();
            String plan = adviceSection(text, "具体方案");
            if (plan.isBlank() || !text.contains("事件性质") || !text.contains("行动步骤")) {
                return fallback;
            }
            if (!text.startsWith("综合建议")) {
                text = "综合建议：\n" + text;
            }
            if (!text.contains("给顾客的参考话术")) {
                text = text + "\n4. 给顾客的参考话术：" + fallbackScript;
            }
            return text;
        } catch (Exception ex) {
            log.warn("按用户方案改写建议失败: {}", ex.getMessage());
            return fallback;
        }
    }

    private String adviceSection(String advice, String label) {
        String text = ClaimTexts.empty(advice);
        String marker = label + "：";
        int start = text.indexOf(marker);
        if (start < 0) {
            marker = label + ":";
            start = text.indexOf(marker);
        }
        if (start < 0) {
            return "";
        }
        int body = start + marker.length();
        int next = text.length();
        java.util.regex.Matcher matcher = java.util.regex.Pattern.compile("\\n\\s*\\d+\\.\\s*").matcher(text);
        if (matcher.find(body)) {
            next = matcher.start();
        }
        return text.substring(body, next).trim();
    }

    private String blankSection(String value, String fallback) {
        return ClaimTexts.blank(value) ? fallback : value;
    }

    private void discard(Long caseId) {
        List<ClaimMessage> messages = messageMapper.selectList(new LambdaQueryWrapper<ClaimMessage>()
                .eq(ClaimMessage::getCaseId, caseId));
        for (ClaimMessage message : messages) {
            messageMapper.deleteById(message.getId());
        }
        caseMapper.deleteById(caseId);
    }

    private String openingScript() {
        return "这句话里没有识别到投诉信息。请按这个说法发，尽量带上顾客、购买时间、门店、产品和具体问题：\n"
                + "顾客张三反馈上周在克西路店买的羊肉太硬了。";
    }

    private boolean hasClaimFact(ClaimCase claim) {
        return !ClaimTexts.blank(claim.getCustomerName())
                || !ClaimTexts.blank(claim.getStoreName())
                || !ClaimTexts.blank(claim.getProductName())
                || !ClaimTexts.blank(claim.getSymptom())
                || !ClaimTexts.blank(claim.getPurchaseDate())
                || !ClaimTexts.blank(claim.getCustomerDemand())
                || !ClaimTexts.blank(claim.getProductCategory())
                || !ClaimTexts.blank(claim.getLogisticsSummary())
                || !ClaimTexts.blank(claim.getCookingMethod());
    }

    /** 模型没解析成功时，才用规则补这几个字段。 */
    private void normalizeFacts(ClaimCase claim, String text) {
        String name = ClaimTexts.customerNameOf(text);
        if (!name.isBlank()) {
            claim.setCustomerName(ClaimTexts.clip(name, 64));
        }
        String store = ClaimTexts.storeNameOf(text);
        if (!store.isBlank()) {
            claim.setStoreName(ClaimTexts.clip(store, 128));
        }
        String product = ClaimTexts.productNameOf(text);
        if (!product.isBlank()) {
            claim.setProductName(ClaimTexts.clip(product, 255));
        }
        String symptom = symptomOf(text);
        if (!symptom.isBlank()) {
            claim.setSymptom(ClaimTexts.clip(symptom, 255));
        }
        String date = ClaimTexts.purchaseDateOf(text, today());
        if (!date.isBlank()) {
            claim.setPurchaseDate(date);
        }
    }

    private LocalDate today() {
        return LocalDate.now(ZoneId.of("Asia/Shanghai"));
    }

    private ClaimCase current(String conversationId) {
        return caseMapper.selectOne(new LambdaQueryWrapper<ClaimCase>()
                .eq(ClaimCase::getConversationId, conversationId)
                .eq(ClaimCase::getStatus, ClaimCase.COLLECTING)
                .orderByDesc(ClaimCase::getId)
                .last("limit 1"));
    }

    private ClaimCase latestRecommended(String conversationId) {
        // 按最近更新：从历史档案重新打开并重出建议后，后续改动落到这份档案
        return caseMapper.selectOne(new LambdaQueryWrapper<ClaimCase>()
                .eq(ClaimCase::getConversationId, conversationId)
                .eq(ClaimCase::getStatus, ClaimCase.RECOMMENDED)
                .orderByDesc(ClaimCase::getUpdateTime)
                .orderByDesc(ClaimCase::getId)
                .last("limit 1"));
    }

    private ClaimCase create(ClaimInbound inbound, String conversationId) {
        ClaimCase claim = new ClaimCase();
        claim.setConversationId(conversationId);
        claim.setSenderId(ClaimTexts.empty(inbound.senderId()));
        claim.setSenderName(ClaimTexts.empty(inbound.senderName()));
        claim.setStatus(ClaimCase.COLLECTING);
        claim.setCustomerName("");
        claim.setCustomerPhone("");
        claim.setCustomerAddress("");
        claim.setMemberNo("");
        claim.setCustomerType("");
        claim.setConsumeSummary("");
        claim.setProductCategory("");
        claim.setProductName("");
        claim.setProductSpec("");
        claim.setStoreName("");
        claim.setPurchaseDate("");
        claim.setOrderNo("");
        claim.setLogisticsNo("");
        claim.setLogisticsSummary("");
        claim.setSymptom("");
        claim.setSymptomCode("");
        claim.setCookingMethod("");
        claim.setCustomerDemand("");
        claim.setPendingSlot("");
        claim.setSkippedSlots("");
        claim.setSopTitle("");
        claim.setRecommendation("");
        claim.setRecommendationBasis("");
        claim.setSimilarCaseIds("");
        claim.setReferenceToken("");
        claim.setReferenceView("");
        claim.setAdviceDecision("");
        claim.setSessionWebhook(ClaimTexts.clip(ClaimTexts.empty(inbound.sessionWebhook()), 1000));
        caseMapper.insert(claim);
        return claim;
    }

    private List<String> saveFiles(Long caseId, List<ClaimFile> files) {
        List<String> names = new ArrayList<>();
        if (files == null) {
            return names;
        }
        for (ClaimFile file : files) {
            if (file.bytes() == null || file.bytes().length == 0) {
                continue;
            }
            String name = ClaimTexts.blank(file.fileName()) ? file.kind() : file.fileName();
            String path = fileStorage.save(caseId, name, file.bytes());
            ClaimEvidence evidence = new ClaimEvidence();
            evidence.setCaseId(caseId);
            evidence.setFileType(ClaimTexts.empty(file.kind()).isBlank() ? "file" : file.kind());
            evidence.setFileName(name);
            evidence.setStoragePath(path);
            evidence.setFileSize((long) file.bytes().length);
            evidenceMapper.insert(evidence);
            names.add(name);
        }
        return names;
    }

    private void applyFacts(ClaimCase claim, String text, boolean hasFile) {
        String slot = ClaimTexts.empty(claim.getPendingSlot());
        if (ClaimTexts.isSkipPhrase(text) && !slot.isBlank()) {
            claim.setSkippedSlots(ClaimTexts.addSkip(claim.getSkippedSlots(), slot));
            return;
        }
        if (!text.isBlank()) {
            if (!applyAi(claim, text)) {
                extractLocal(claim, text);
                normalizeFacts(claim, text);
            } else {
                fillGaps(claim, text);
            }
            rememberNewCustomer(claim);
        }
        if ("evidence".equals(slot) && hasFile) {
            return;
        }
        if (!slot.isBlank() && !text.isBlank() && !filled(claim, slot)) {
            writeSlot(claim, slot, text);
        }
    }

    /** 一句话里可能同时有姓名、电话、门店、产品和现象，先拆开再决定下一问。 */
    private void extractLocal(ClaimCase claim, String text) {
        setPhone(claim, ClaimTexts.phoneOf(text));
        setIfBlank(claim::getCustomerAddress, claim::setCustomerAddress, ClaimTexts.addressOf(text));
        setIfBlank(claim::getCustomerName, claim::setCustomerName, nameOf(text));
        setIfBlank(claim::getStoreName, claim::setStoreName, storeOf(text));
        setIfBlank(claim::getProductName, claim::setProductName, productOf(text));
        setIfBlank(claim::getSymptom, claim::setSymptom, symptomOf(text));
        setIfBlank(claim::getCustomerType, claim::setCustomerType, customerType(text));
        setIfBlank(claim::getCustomerDemand, claim::setCustomerDemand, demandOf(text));
        setIfBlank(claim::getCookingMethod, claim::setCookingMethod, cookingOf(text));
        setIfBlank(claim::getConsumeSummary, claim::setConsumeSummary, consumeOf(text));
        setIfBlank(claim::getLogisticsSummary, claim::setLogisticsSummary, logisticsOf(text));
        String logistics = text.replaceAll(".*?(SF\\d{8,}).*", "$1");
        if (ClaimTexts.blank(claim.getLogisticsNo()) && logistics.startsWith("SF")) {
            claim.setLogisticsNo(logistics);
        }
    }

    private void writeSlot(ClaimCase claim, String slot, String text) {
        switch (slot) {
            case "customerPhone" -> setPhone(claim, ClaimTexts.phoneOf(text));
            case "customerName" -> {
                if (text.length() <= 8) {
                    setIfBlank(claim::getCustomerName, claim::setCustomerName, text);
                }
            }
            case "storeName" -> setIfBlank(claim::getStoreName, claim::setStoreName,
                    ClaimTexts.storeNameOf(text).isBlank() && text.length() <= 16 ? text : ClaimTexts.storeNameOf(text));
            case "productName" -> setIfBlank(claim::getProductName, claim::setProductName,
                    ClaimTexts.productNameOf(text).isBlank() && text.length() <= 16 ? text : ClaimTexts.productNameOf(text));
            case "symptom" -> setIfBlank(claim::getSymptom, claim::setSymptom,
                    symptomOf(text).isBlank() && text.length() <= 16 ? text : symptomOf(text));
            case "customerDemand" -> setIfBlank(claim::getCustomerDemand, claim::setCustomerDemand, text);
            case "customerType" -> setIfBlank(claim::getCustomerType, claim::setCustomerType, customerType(text).isBlank() ? text : customerType(text));
            case "consumeSummary" -> setIfBlank(claim::getConsumeSummary, claim::setConsumeSummary, text);
            case "cookingMethod" -> setIfBlank(claim::getCookingMethod, claim::setCookingMethod, text);
            case "logisticsSummary" -> setIfBlank(claim::getLogisticsSummary, claim::setLogisticsSummary, text);
            default -> {
            }
        }
    }

    /** 模型先解析。成功则规则不再改姓名、门店、产品和现象。 */
    private boolean applyAi(ClaimCase claim, String latest) {
        if (!aiChatService.isEnabled() || latest.isBlank()) {
            return false;
        }
        String system = """
                你是理赔信息抽取器。只分析用户最新这一句话里已经说出的事实。
                没提到的字段用空字符串，不要编造，不要把整句原文塞进一个字段。
                和投诉无关的寒暄，所有字段都留空。
                机器人之前的提问不算用户提供的信息。
                今天是 %s。上周、上星期指上一个自然周周一到周日，写成 YYYY-MM-DD～YYYY-MM-DD，不要保留「上周」。
                只写了月日、没有年份时，用今年，例如 11月9日写成 %s-11-09。
                购买人、收件人、收货人、订货人、姓名后面的才是顾客姓名。「顾客反馈」「客户反馈」不是姓名。
                购买地址写完整，不要只写到区。购买店铺、购买店面写店名或平台，例如上海抖店。
                购买产品只写货品，件数写入规格。订单号、顺丰物流单号分开写。
                反馈点是现象，保留完整问题。顿号并列的都要保留，「产品-不香、不好吃」不要收成「不香」。
                没有分类前缀时写成「产品+问题」，例如羊肉太硬，不要只写太硬或肉太硬。
                示例：顾客张三反馈上周在克西路店买的羊肉太硬了
                → customerName=张三，storeName=克西路店，productName=羊肉，symptom=羊肉太硬，purchaseDate=%s。
                示例：1.购买人：邢丽 13800001111
                购买地址：山西省太原市小店区龙城街道星河湾6号园60栋1301
                2.购买店铺：上海抖店【订单号：123456】
                3.购买时间：11月9日
                4.购买产品：小羯羊精品羊腿纯肉 1件
                5.物流单号：顺丰速运 SF1000000000000
                6.反馈点：顾客反馈收到的货品带骨，不是羊腿纯肉
                → customerName=邢丽，customerPhone=13800001111，customerAddress=山西省太原市小店区龙城街道星河湾6号园60栋1301，storeName=上海抖店，orderNo=123456，purchaseDate=%s-11-09，productName=小羯羊精品羊腿纯肉，productSpec=1件，logisticsNo=SF1000000000000，symptom=货品带骨，不是羊腿纯肉。
                只输出一个 JSON 对象，字段为：customerName, customerPhone, customerAddress, memberNo, customerType, consumeSummary, productCategory, productName, productSpec, storeName, purchaseDate, orderNo, logisticsNo, logisticsSummary, symptom, cookingMethod, customerDemand。
                customerType 只能是 新客、老客 或空字符串。
                牛羊肉坏了、变质、不新鲜写成「肉坏了」，不要写成坏果。坏果只用于蔬菜和水果。
                """.formatted(today().toString(), today().getYear(), ClaimTexts.purchaseDateOf("上周", today()), today().getYear());
        try {
            String raw = aiChatService.chat(system, "已记录：\n" + snapshot(claim) + "\n用户最新一句：\n" + latest, null, 0.1);
            JsonNode node = readJson(raw);
            if (node == null) {
                return false;
            }
            setIfBlank(claim::getCustomerName, claim::setCustomerName, json(node, "customerName"));
            setPhone(claim, json(node, "customerPhone"));
            setIfBlank(claim::getCustomerAddress, claim::setCustomerAddress, json(node, "customerAddress"));
            setIfBlank(claim::getMemberNo, claim::setMemberNo, json(node, "memberNo"));
            String type = json(node, "customerType");
            if ("新客".equals(type) || "老客".equals(type)) {
                setIfBlank(claim::getCustomerType, claim::setCustomerType, type);
            }
            setIfBlank(claim::getConsumeSummary, claim::setConsumeSummary, json(node, "consumeSummary"));
            setIfBlank(claim::getProductCategory, claim::setProductCategory, json(node, "productCategory"));
            setIfBlank(claim::getProductName, claim::setProductName, json(node, "productName"));
            setIfBlank(claim::getProductSpec, claim::setProductSpec, json(node, "productSpec"));
            setIfBlank(claim::getStoreName, claim::setStoreName, json(node, "storeName"));
            setIfBlank(claim::getPurchaseDate, claim::setPurchaseDate, json(node, "purchaseDate"));
            setIfBlank(claim::getOrderNo, claim::setOrderNo, json(node, "orderNo"));
            setIfBlank(claim::getLogisticsNo, claim::setLogisticsNo, json(node, "logisticsNo"));
            setIfBlank(claim::getLogisticsSummary, claim::setLogisticsSummary, json(node, "logisticsSummary"));
            setIfBlank(claim::getSymptom, claim::setSymptom, json(node, "symptom"));
            setIfBlank(claim::getCookingMethod, claim::setCookingMethod, json(node, "cookingMethod"));
            setIfBlank(claim::getCustomerDemand, claim::setCustomerDemand, json(node, "customerDemand"));
            return true;
        } catch (Exception ex) {
            log.warn("理赔字段抽取失败: {}", ex.getMessage());
            return false;
        }
    }

    /** 模型没填到的手机号和顺丰单号用原文补上。姓名、地址、店铺、现象不再用规则改。 */
    private void fillGaps(ClaimCase claim, String text) {
        setPhone(claim, ClaimTexts.phoneOf(text));
        String logistics = text.replaceAll("(?s).*?(SF\\d{8,}).*", "$1");
        if (ClaimTexts.blank(claim.getLogisticsNo()) && logistics.startsWith("SF")) {
            claim.setLogisticsNo(logistics);
        }
    }

    private boolean ready(ClaimCase claim) {
        return filled(claim, "customerPhone") && filled(claim, "customerName") && filled(claim, "storeName")
                && filled(claim, "productName") && filled(claim, "symptom") && filled(claim, "customerDemand")
                && filled(claim, "customerType") && (newCustomer(claim) || filled(claim, "consumeSummary"))
                && (!needCooking(claim) || filled(claim, "cookingMethod"))
                && (!needLogistics(claim) || filled(claim, "logisticsSummary"))
                && (!needEvidence(claim) || filled(claim, "evidence"));
    }

    private String nextQuestion(ClaimCase claim) {
        if (!filled(claim, "customerPhone")) return slot("customerPhone", "请发购买人手机号。没有就回复「没有」。");
        if (!filled(claim, "customerName")) return slot("customerName", "请发购买人姓名。");
        if (!filled(claim, "storeName")) return slot("storeName", "请发购买门店或平台，例如克西路店、天猫、京东、微商城。");
        if (!filled(claim, "productName")) return slot("productName", "请发产品名称，有重量或件数也一起说。");
        if (!filled(claim, "symptom")) return slot("symptom", "请说明具体问题，例如膻味、肉老、开化、缺斤、异物、坏果、发货地。");
        if (!filled(claim, "customerDemand")) return slot("customerDemand", "请说明顾客诉求：补发、退款、换货，或者索赔金额。");
        if (!filled(claim, "customerType")) return slot("customerType", "请说明这位顾客是新客还是老客。");
        if (!newCustomer(claim) && !filled(claim, "consumeSummary")) return slot("consumeSummary", "请补充消费情况：大概买过几次，有没有买过同款。查不到就回复「没有」。");
        if (needCooking(claim) && !filled(claim, "cookingMethod")) return slot("cookingMethod", "请补充解冻方式和烹饪方式，例如清炖、红烧、火锅，以及炖了多久。");
        if (needLogistics(claim) && !filled(claim, "logisticsSummary")) return slot("logisticsSummary", "请补充物流单号、运输时长、是否开化或破损。没有单号就回复「没有」。");
        if (needEvidence(claim) && !filled(claim, "evidence")) return slot("evidence", "请在这个聊天里发照片或视频。没有就回复「没有照片」。");
        return null;
    }

    private String pendingOf(String question) {
        int split = question.indexOf('|');
        return split < 0 ? "" : question.substring(0, split);
    }

    private String slot(String code, String question) {
        return code + "|" + question;
    }

    private String finish(ClaimCase claim, ClaimPace pace) {
        if (pace != null) {
            pace.startWaiting();
        }
        try {
            String symptomBefore = ClaimTexts.empty(claim.getSymptom());
            keepFullPhenomenon(claim);
            boolean symptomGrew = !symptomBefore.equals(ClaimTexts.empty(claim.getSymptom()));
            String blob = complaintBlob(claim);
            ClaimSopNode symptom = sopService.matchSymptom(blob);
            ClaimSopNode action = sopService.pickAction(symptom, claim);
            if (symptom != null) {
                claim.setSymptomCode(symptom.getNodeCode());
            }
            claim.setSopTitle(action == null ? "" : action.getTitle());
            if (ClaimTexts.blank(claim.getSymptomCategory()) || symptomGrew) {
                claim.setSymptomCategory(ClaimSymptomCategory.classify(claim.getSymptom(), claim.getProductName(),
                        claim.getProductCategory(), "", claim.getLogisticsSummary()));
            }
            if (ClaimTexts.blank(claim.getProductGroup()) || symptomGrew) {
                claim.setProductGroup(ClaimProductGroup.of(claim.getProductName(), claim.getProductCategory(), claim.getSymptom()));
            }
            HistoryMatches matches = matchHistory(claim, null);
            claim.setSimilarCaseIds(matches.ids());
            String evidence = evidence(claim, symptom, action, matches);
            String suggestion = suggest(claim, action, matches, evidence);
            saveReferences(claim, matches);
            claim.setRecommendation(suggestion);
            claim.setRecommendationBasis(evidence);
            claim.setStatus(ClaimCase.RECOMMENDED);
            claim.setPendingSlot("");
            caseMapper.updateById(claim);
            attachSessionButtons(claim, adviceLinkButtons(claim));
            return suggestion;
        } finally {
            if (pace != null) {
                pace.stopWaiting();
            }
        }
    }

    private String suggest(ClaimCase claim, ClaimSopNode action, HistoryMatches matches, String evidence) {
        String raw;
        String name = ClaimSymptomCategory.natureName(action == null ? "" : action.getTitle(), matches.category());
        if (!matches.judged()) {
            raw = advice("历史对照没有完成，本次问题还不能定论。",
                    "请人工核对现象、产品和顾客诉求，特殊索赔先对照消协法分流。",
                    "先不要自动给惩罚性赔偿，按「" + name + "」人工定方案。",
                    "您好，这边先帮您核实情况和凭证，核实清楚后再给您明确处理方案，请您稍等。");
        } else {
            // 没有完全等价历史时也要走合成：用相似案例、同大类人工建议、SOP 举一反三，禁止写「没有等价的历史参照」。
            String drafted = synthesize(claim, sopSentence(claim, action), evidence);
            if (saysNoHistory(drafted)) {
                raw = analogyFallback(name, matches);
            } else {
                raw = asAdvice(withoutNoHistoryClaim(drafted));
                if (saysNoHistory(raw)) {
                    raw = analogyFallback(name, matches);
                }
            }
        }
        return polish(claim, raw);
    }

    private boolean saysNoHistory(String text) {
        String value = ClaimTexts.empty(text);
        return value.contains("没有等价的历史参照")
                || value.contains("没有历史参照案例")
                || value.contains("没有可参照的历史")
                || value.contains("没有历史参照");
    }

    /** 模型仍写出「没有历史」时的可执行兜底：按大类/相似案例口径给方案，不报没有参照。 */
    private String analogyFallback(String name, HistoryMatches matches) {
        boolean hasSimilar = matches != null && !matches.similar.isEmpty();
        String nature = "按「" + name + "」定性，对照消协法和同类处理经验定责任与理赔口径。";
        String actions = "核实证据、客群和责任；核对物流时效、物流轨迹，并结合收货地址远近综合研判；顾客索赔时先分流食安十倍还是欺诈赔三。";
        String plan = hasSimilar
                ? "举一反三参照同大类相似案例的结案方式处理，未核实前不承诺惩罚性赔偿。"
                : "按「" + name + "」及理赔 SOP 处理，未核实前不承诺惩罚性赔偿。";
        return advice(nature, actions, plan,
                "您好，非常抱歉给您带来不便。我们会按核实结果给您补发或补偿，请您配合提供照片或凭证。");
    }

    /** 出稿后再卡一次：样品取回、物流核查、参考话术不写退款。 */
    private String polish(ClaimCase claim, String advice) {
        String complaint = "";
        if (claim != null) {
            complaint = ClaimTexts.empty(claim.getSymptom()) + "\n"
                    + ClaimTexts.empty(claim.getProductName()) + "\n"
                    + ClaimTexts.empty(claim.getCustomerDemand());
        }
        return ClaimAdvicePolish.apply(complaint, advice);
    }

    /** 综合建议固定四段：事件性质、行动步骤、具体方案、给顾客的参考话术。 */
    private String advice(String nature, String actions, String plan, String script) {
        return ClaimTexts.advice(nature, actions, plan, script);
    }

    /** 模型没按四段写时，退回按历史、消协法和 SOP 的固定格式。 */
    private String asAdvice(String answer) {
        String text = ClaimTexts.empty(answer).trim()
                .replace("事件定性", "事件性质")
                .replace("行动要素", "行动步骤");
        if (!text.contains("事件性质") || !text.contains("行动步骤") || !text.contains("具体方案")) {
            return advice("按历史参照案例、消协法和理赔 SOP 定性。",
                    "核对现象、证据和客群；特殊索赔先按消协法分流。",
                    "按历史参照案例的结案方式处理，未核实前不承诺惩罚性赔偿。",
                    "您好，非常抱歉给您带来不便。我们先核实订单和货品情况，质量问题会给您补发或补偿，请您稍等。");
        }
        if (!text.contains("给顾客的参考话术")) {
            text = text + "\n4. 给顾客的参考话术：您好，非常抱歉给您带来不便。我们会按核实结果给您处理，请您配合提供照片或消费凭证。";
        }
        if (!text.startsWith("综合建议")) {
            text = "综合建议：\n" + text;
        }
        return text;
    }

    /** 模型仍可能套「没有历史参照」类空结论，整行删掉。 */
    private String withoutNoHistoryClaim(String decision) {
        StringBuilder kept = new StringBuilder();
        for (String line : ClaimTexts.empty(decision).split("\\n")) {
            if (line.contains("没有历史参照案例")
                    || line.contains("没有等价的历史参照")
                    || line.contains("没有可参照的历史")
                    || line.contains("没有历史参照")) {
                continue;
            }
            if (!kept.isEmpty()) {
                kept.append('\n');
            }
            kept.append(line);
        }
        return kept.toString().trim();
    }

    /** 高于 0.85 的参照、相似案例，以及全部特殊案例，供免登页按等价度分 tab。 */
    private String saveReferences(ClaimCase claim, HistoryMatches matches) {
        List<RefMark> marks = new ArrayList<>();
        collectMarks(marks, matches.actionable, "ref", 0.85, false);
        collectMarks(marks, matches.similar, "similar", 0.85, false);
        collectMarks(marks, matches.special, "special", 0.8, true);
        if (marks.isEmpty()) {
            claim.setReferenceView("");
        } else {
            marks.sort(Comparator.comparingDouble(RefMark::getScore).reversed());
            if (marks.size() > 40) {
                marks.subList(40, marks.size()).clear();
            }
            try {
                claim.setReferenceView(objectMapper.writeValueAsString(marks));
            } catch (Exception ex) {
                log.warn("历史参照页数据写入失败: {}", ex.getMessage());
                claim.setReferenceView("");
            }
        }
        if (ClaimTexts.blank(claim.getReferenceToken())) {
            claim.setReferenceToken(UUID.randomUUID().toString().replace("-", ""));
        }
        return refsUrl(claim);
    }

    /** 建议卡片按钮：参照/消协法链接 + 会话内「结束本单」回调。 */
    public List<ClaimAction> adviceButtons(ClaimCase claim) {
        List<ClaimAction> buttons = new ArrayList<>(adviceLinkButtons(claim));
        if (claim != null) {
            buttons.add(closeButton());
        }
        return buttons;
    }

    private String refsUrl(ClaimCase claim) {
        String base = publicBase();
        if (base.isBlank() || ClaimTexts.blank(claim.getReferenceView()) || ClaimTexts.blank(claim.getReferenceToken())) {
            return "";
        }
        return base + "/claim/refs/" + claim.getReferenceToken();
    }

    private String publicBase() {
        String base = ClaimTexts.empty(claimProperties.getPublicBaseUrl());
        while (base.endsWith("/")) {
            base = base.substring(0, base.length() - 1);
        }
        return base;
    }

    private void collectMarks(List<RefMark> marks, List<Ranked> rows, String kind, double floor, boolean includeFloor) {
        for (Ranked item : rows) {
            boolean keep = includeFloor ? item.similarity >= floor : item.similarity > floor;
            if (!keep || item.row == null || item.row.id() <= 0) {
                continue;
            }
            RefMark mark = new RefMark();
            mark.setId(item.row.id());
            mark.setScore(item.similarity);
            mark.setKind(kind);
            mark.setSource(item.row.source());
            marks.add(mark);
        }
    }

    private String synthesize(ClaimCase claim, String sop, String evidence) {
        String fallback = advice("按历史参照案例、消协法和理赔 SOP 定性。",
                "核对现象、证据和客群；特殊索赔先按消协法分流。",
                "按历史参照案例的结案方式处理，未核实前不承诺惩罚性赔偿。",
                "您好，非常抱歉给您带来不便。我们先核实订单和货品情况，质量问题会给您补发或补偿，请您稍等。");
        if (!aiChatService.isEnabled()) {
            return fallback;
        }
        String system = """
                你是小巴依理赔助手。先看历史参照案例怎么结案，再对照消协法适用依据，再对照理赔 SOP，只写综合建议。
                以「综合建议：」开头，后面只写这四行，不要多写别的标题：
                1. 事件性质：这次投诉属于什么问题，责任倾向是质量、物流还是服务，能不能理赔；有索赔时写清走食安十倍、欺诈赔三，还是只补发补偿。
                2. 行动步骤：要核实什么、要什么证据、看新客还是老客。这一段必须写明核对物流时效和物流轨迹，并结合收货地址远近综合研判。样品只在无法直接判定的异物（如动物芯片、疑似玻璃）时写取回核验；头发、花椒等能直接判定的异物，以及膻味、腥味、异味，都不要写取回或寄回。
                3. 具体方案：补发、换货或赔偿怎么做，写清数量、金额和责任归属。常规不做退款，不要把退款写成默认方案。
                4. 给顾客的参考话术：客服可直接发给顾客的原话，一两段，口语、致歉、说明下一步。不要出现退款、退货、退钱。不要写内部追责，不要对顾客念法条编号，除非顾客已经主张索赔。
                每项一到两句。不要罗列案例，不要写依据标题。
                下面三条优先于历史案例和 SOP 里的相反写法：仅无法判定的异物安排取回样品；可直接判定的异物和异味类问题都不取回；行动步骤每次都核对物流时效、物流轨迹，并结合收货地址远近综合研判；参考话术不写退款。
                禁止写「没有等价的历史参照」「没有历史参照案例」「没有可参照的历史」。没有完全等价历史时，必须举一反三：优先迁移相似案例结案方式，其次同大类人工采纳建议，再对照 SOP 和消协法，直接给出可执行方案。
                特殊案例不能当作这次的处理动作。有完全等价历史参照时，相似案例只作辅证；没有完全等价历史参照时，相似案例就是举一反三的主参照。
                货品不够、漏装不要写成缺斤，不要写退一赔三。缺斤查实且构成虚标/欺诈才写退一赔三，异物或变质索赔查实才写十倍且不足按 1000 元。
                包装漏气、口感、肥瘦等无安全风险的，只补发或补偿，不要写惩罚性赔偿。
                牛羊肉坏了不要写成蔬菜坏果。用中文，不要输出 JSON。
                证据里有人工完全采纳或部分采纳的建议时，具体方案向那些靠拢。已退回的方案不要再写。
                证据里有「用户要修改当前这条综合建议」时，按用户这句话改提到的部分，没提到的部分保持原意，不要复述刚被退回的方案。
                """;
        try {
            String answer = aiChatService.chat(system, "档案：\n" + snapshot(claim) + "\n\n" + evidence + "\n\nSOP：" + sop, null, 0.2);
            return ClaimTexts.blank(answer) ? fallback : answer.trim();
        } catch (Exception ex) {
            log.warn("理赔建议生成失败: {}", ex.getMessage());
            return fallback;
        }
    }

    private String sopSentence(ClaimCase claim, ClaimSopNode action) {
        if (action == null) {
            String name = ClaimSymptomCategory.natureName("", claim == null ? "" : claim.getSymptomCategory());
            return "没有命中具体流程分支，按「" + name + "」定方案。";
        }
        return "按「" + action.getTitle() + "」处理：" + ClaimTexts.empty(action.getContent());
    }

    private String evidence(ClaimCase claim, ClaimSopNode symptom, ClaimSopNode action, HistoryMatches matches) {
        StringBuilder text = new StringBuilder();
        appendRevision(text);
        appendLaw(text, claim);
        String category = ClaimTexts.empty(matches.category());
        String productGroup = ClaimTexts.empty(matches.productGroup());
        if (!category.isBlank()) {
            text.append("现象大类：").append(category);
            if (!productGroup.isBlank() && !ClaimProductGroup.OTHER.equals(productGroup)) {
                text.append("，产品：").append(productGroup);
            }
            text.append("。先在这一范围对照。");
            if (matches.sameIssueWidened()) {
                text.append("同一产品里没有水份问题的等价案例，已把这一产品大类里的水份问题一并对照。");
            }
            text.append("\n");
        }
        if (!matches.judged()) {
            text.append("历史参照案例：双向 NLI 没有完成，请先按消协法、SOP 和同大类人工建议给出可执行方案，不要写「没有历史参照」。\n");
        } else if (matches.actionable.isEmpty()) {
            text.append("历史参照案例：这一类里没有现象等价度达到 0.9 的完全等价记录。");
            if (!matches.similar.isEmpty()) {
                text.append("请用下方相似案例举一反三，迁移结案口径，写出可执行方案。");
            } else {
                text.append("请按同大类人工建议、SOP 和消协法举一反三，写出可执行方案。");
            }
            text.append("禁止写「没有等价的历史参照」「没有历史参照案例」。\n");
        } else {
            text.append("历史参照案例（双向 NLI 等价度不低于 0.9）：\n");
            appendCases(text, matches.actionable);
        }
        if (!matches.special.isEmpty()) {
            text.append("特殊案例（现象等价，但无需理赔或不做处理）：\n");
            appendCases(text, matches.special);
        }
        if (!matches.similar.isEmpty()) {
            if (matches.actionable.isEmpty()) {
                text.append("相似/近邻案例（本次作举一反三主参照，迁移结案口径，不要照抄产品名）：\n");
            } else {
                text.append("相似案例（等价度 0.8～0.9）：\n");
            }
            appendCases(text, matches.similar);
        }
        if (symptom != null) {
            text.append("SOP 现象：").append(symptom.getTitle()).append("。").append(ClaimTexts.empty(symptom.getContent())).append("\n");
        }
        if (action != null && (symptom == null || !action.getNodeCode().equals(symptom.getNodeCode()))) {
            text.append("SOP 处理：").append(action.getTitle()).append("。").append(ClaimTexts.empty(action.getContent())).append("\n");
        }
        appendDecisions(text, matches.category(), matches.productGroup());
        return text.toString().trim();
    }

    /** 用户在聊天里指出这条综合建议哪里不行，只放进下一次出稿。 */
    private void appendRevision(StringBuilder text) {
        String note = revisionNote.get();
        if (ClaimTexts.blank(note)) {
            return;
        }
        text.append("用户要修改当前这条综合建议，在聊天里说：")
                .append(ClaimTexts.clip(note, 300))
                .append("\n按这句话改提到的部分，没提到的部分保持原意，不要照抄已退回的建议。\n");
    }

    /** 只放进生成综合建议的证据，不写进钉钉聊天回复。 */
    private void appendLaw(StringBuilder text, ClaimCase claim) {
        String demand = claim == null ? "" : ClaimTexts.empty(claim.getCustomerDemand());
        String symptom = claim == null ? "" : ClaimTexts.empty(claim.getSymptom());
        if (ClaimConsumerLaw.specialClaim(demand, symptom)) {
            text.append("顾客有特殊索赔要求，必须先按下面消协法/食安法适用依据分流，再对照历史和 SOP。综合建议里不要贴出法条全文，不要写「消协法适用依据」标题：\n");
        } else {
            text.append("先对照下面消协法适用依据，再看历史和 SOP。没有核实前不要承诺惩罚性赔偿。综合建议里不要贴出法条全文，不要写「消协法适用依据」标题：\n");
        }
        text.append(consumerLaw()).append("\n");
    }

    private String consumerLaw() {
        return lawService.text();
    }

    /** 同一现象大类、同一产品里，人工采纳或退回过的建议。 */
    private void appendDecisions(StringBuilder text, String category, String productGroup) {
        if (ClaimTexts.blank(category)) {
            return;
        }
        List<ClaimAdviceDecision> rows = loadDecisions(category, productGroup);
        if (rows.isEmpty() && !ClaimTexts.blank(productGroup) && !ClaimProductGroup.OTHER.equals(productGroup)) {
            rows = loadDecisions(category, "");
        }
        int kept = 0;
        int rejected = 0;
        StringBuilder block = new StringBuilder();
        for (ClaimAdviceDecision row : rows) {
            if (ClaimAdviceDecision.REDO.equals(row.getDecision())) {
                if (rejected >= 3 || ClaimTexts.blank(row.getOriginalAdvice())) {
                    continue;
                }
                rejected++;
                block.append("- 已退回，不要照抄：").append(ClaimTexts.clip(row.getOriginalAdvice(), 180)).append('\n');
                continue;
            }
            if (kept >= 5 || ClaimTexts.blank(row.getFinalAdvice())) {
                continue;
            }
            kept++;
            String label = ClaimAdviceDecision.PARTIAL.equals(row.getDecision()) ? "部分采纳" : "完全采纳";
            block.append("- ").append(label).append("：").append(ClaimTexts.clip(row.getFinalAdvice(), 180)).append('\n');
        }
        if (block.isEmpty()) {
            return;
        }
        text.append("人工处理过的建议（同现象大类、同产品，优先参照）：\n").append(block);
    }

    private List<ClaimAdviceDecision> loadDecisions(String category, String productGroup) {
        LambdaQueryWrapper<ClaimAdviceDecision> query = new LambdaQueryWrapper<ClaimAdviceDecision>()
                .eq(ClaimAdviceDecision::getSymptomCategory, category)
                .orderByDesc(ClaimAdviceDecision::getId)
                .last("limit 20");
        if (!ClaimTexts.blank(productGroup) && !ClaimProductGroup.OTHER.equals(productGroup)) {
            query.eq(ClaimAdviceDecision::getProductGroup, productGroup);
        }
        return decisionMapper.selectList(query);
    }

    private void appendCases(StringBuilder text, List<Ranked> rows) {
        int index = 1;
        for (Ranked item : rows) {
            RefRow row = item.row;
            String origin = "archive".equals(row.source()) ? "档案" : "历史";
            text.append(index++).append(". ").append(origin)
                    .append(" 等价度 ").append(String.format(java.util.Locale.ROOT, "%.2f", item.similarity)).append(" ")
                    .append(ClaimTexts.empty(row.date())).append(" ")
                    .append(ClaimTexts.empty(row.customerName())).append(" ")
                    .append(ClaimTexts.empty(row.phenomenon())).append(" / ")
                    .append(ClaimTexts.empty(row.productName()))
                    .append(" → ").append(clipOpinion(row))
                    .append("（").append(ClaimTexts.empty(row.judgment())).append("）\n");
        }
    }

    private String clipOpinion(RefRow item) {
        String opinion = ClaimTexts.empty(item.opinion());
        if (opinion.isBlank()) {
            opinion = ClaimTexts.empty(item.resultText());
        }
        return ClaimTexts.clip(opinion.replace("\n", " "), 80);
    }

    private HistoryMatches matchHistory(ClaimCase claim, Consumer<String> progress) {
        if (ClaimTexts.blank(claim.getSymptomCategory())) {
            claim.setSymptomCategory(ClaimSymptomCategory.classify(claim.getSymptom(), claim.getProductName(),
                    claim.getProductCategory(), "", claim.getLogisticsSummary()));
        }
        String category = ClaimTexts.empty(claim.getSymptomCategory());
        String productGroup = ClaimTexts.empty(claim.getProductGroup());
        if (productGroup.isBlank()) {
            productGroup = ClaimProductGroup.of(claim.getProductName(), claim.getProductCategory(), claim.getSymptom());
            claim.setProductGroup(productGroup);
        }
        note(progress, "现象大类：" + category + "，产品：" + productGroup + "。正在对照这一范围的历史案例和档案。");
        List<String> keys = ClaimSymptomCategory.searchKeys(category);
        List<RefRow> pool = loadRefs(claim, keys, productGroup);
        if (pool.isEmpty() && !ClaimProductGroup.OTHER.equals(productGroup)) {
            note(progress, "这个产品在「" + category + "」里还没有记录，改为对照整个大类。");
            pool = loadRefs(claim, keys, "");
        }
        if (pool.isEmpty()) {
            List<String> wider = ClaimSymptomCategory.widenKeys(category);
            if (!wider.isEmpty()) {
                note(progress, "这一类还没有记录，扩大到「" + ClaimSymptomCategory.familyOf(category) + "」。");
                pool = loadRefs(claim, wider, productGroup);
                if (pool.isEmpty() && !ClaimProductGroup.OTHER.equals(productGroup)) {
                    pool = loadRefs(claim, wider, "");
                }
            }
        }
        boolean sameIssueWidened = false;
        if (ClaimTexts.moistureIssue(claim.getSymptom())
                && !productGroup.isBlank() && !ClaimProductGroup.OTHER.equals(productGroup)) {
            if (!(pool instanceof ArrayList<RefRow>)) {
                pool = new ArrayList<>(pool);
            }
            Set<String> seen = new HashSet<>();
            for (RefRow row : pool) {
                seen.add(row.source() + ":" + row.id());
            }
            for (RefRow row : loadRefs(claim, keys, "")) {
                if (!seen.add(row.source() + ":" + row.id())) {
                    continue;
                }
                if (ClaimTexts.moistureIssue(row.phenomenon() + row.opinion())) {
                    pool.add(row);
                    sameIssueWidened = true;
                }
            }
            if (sameIssueWidened) {
                note(progress, "「" + productGroup + "」里没有单独的水份案例，改为对照「" + category + "」里的水份问题。");
            }
        }
        String claimOriginal = complaintOriginal(claim);
        LinkedHashSet<String> phenomena = new LinkedHashSet<>();
        for (RefRow row : pool) {
            if (!row.phenomenon().isBlank()) {
                phenomena.add(row.phenomenon());
            }
        }
        Map<String, Double> exact = new LinkedHashMap<>();
        List<String> pending = new ArrayList<>();
        for (String phenomenon : phenomena) {
            if (ClaimTexts.samePhenomenon(claim.getSymptom(), phenomenon)
                    || ClaimTexts.samePhenomenon(claimOriginal, phenomenon)
                    || ClaimTexts.containsPhenomenon(claim.getSymptom(), phenomenon)
                    || ClaimTexts.containsPhenomenon(claimOriginal, phenomenon)) {
                exact.put(phenomenon, 1.0);
            } else {
                pending.add(phenomenon);
            }
        }
        ClaimPhenomenonNli.NliJudgement judgement = phenomenonNli.judge(claimOriginal, pending, batch -> note(progress, batch));
        List<Ranked> actionable = new ArrayList<>();
        List<Ranked> special = new ArrayList<>();
        List<Ranked> similar = new ArrayList<>();
        boolean moistureClaim = ClaimTexts.moistureIssue(claim.getSymptom());
        boolean judged = pending.isEmpty() || judgement.completed() || !exact.isEmpty();
        if (judged || moistureClaim) {
            for (RefRow row : pool) {
                double similarity = exact.getOrDefault(row.phenomenon(), judgement.scoreOf(row.phenomenon()));
                if (moistureClaim && ClaimTexts.moistureIssue(row.phenomenon() + row.opinion()) && similarity < 0.92) {
                    similarity = 0.92;
                }
                if (similarity < 0.8) {
                    continue;
                }
                Ranked ranked = new Ranked(row, similarity);
                boolean noClaim = ClaimTexts.noClaimOutcome(row.judgment(), row.resultText(), row.opinion(), row.adminResult());
                if (noClaim) {
                    special.add(ranked);
                } else if (similarity >= 0.9) {
                    actionable.add(ranked);
                } else {
                    similar.add(ranked);
                }
            }
        }
        if (!judged && !actionable.isEmpty()) {
            judged = true;
        }
        // 没有完全等价、也没有 0.8+ 相似时，把同池 0.7+ 近邻放进相似列表，供举一反三。
        if (judged && actionable.isEmpty() && similar.isEmpty()) {
            for (RefRow row : pool) {
                double similarity = exact.getOrDefault(row.phenomenon(), judgement.scoreOf(row.phenomenon()));
                if (moistureClaim && ClaimTexts.moistureIssue(row.phenomenon() + row.opinion()) && similarity < 0.92) {
                    similarity = 0.92;
                }
                if (similarity < 0.7 || similarity >= 0.8) {
                    continue;
                }
                if (ClaimTexts.noClaimOutcome(row.judgment(), row.resultText(), row.opinion(), row.adminResult())) {
                    continue;
                }
                similar.add(new Ranked(row, similarity));
            }
        }
        Comparator<Ranked> order = Comparator.comparingDouble((Ranked item) -> item.similarity).reversed();
        actionable.sort(order);
        special.sort(order);
        similar.sort(order);
        return new HistoryMatches(actionable, special, similar, judged, category, productGroup, sameIssueWidened);
    }

    /** 先按现象大类和产品分组取出历史案例和已出建议的档案。 */
    private List<RefRow> loadRefs(ClaimCase claim, List<String> keys, String productGroup) {
        if (keys == null || keys.isEmpty()) {
            return List.of();
        }
        boolean sameProduct = !ClaimTexts.blank(productGroup) && !ClaimProductGroup.OTHER.equals(productGroup);
        List<RefRow> rows = new ArrayList<>();
        List<ClaimHistoryCase> history = historyMapper.selectList(new LambdaQueryWrapper<ClaimHistoryCase>()
                .in(ClaimHistoryCase::getSymptomCategory, keys)
                .eq(sameProduct, ClaimHistoryCase::getProductGroup, productGroup)
                .orderByDesc(ClaimHistoryCase::getId));
        for (ClaimHistoryCase row : history) {
            String phenomenon = phenomenonOriginal(row);
            if (phenomenon.isBlank() || categoryConflict(claim, row.getProductCategory(), row.getProductName(), phenomenon)) {
                continue;
            }
            rows.add(new RefRow("history", row.getId(), phenomenon, row.getComplaintDate(), row.getCustomerName(),
                    row.getProductName(), row.getClaimOpinion(), row.getJudgment(), row.getResultText(), row.getAdminResult()));
        }
        List<ClaimCase> archives = caseMapper.selectList(new LambdaQueryWrapper<ClaimCase>()
                .in(ClaimCase::getSymptomCategory, keys)
                .eq(sameProduct, ClaimCase::getProductGroup, productGroup)
                .eq(ClaimCase::getStatus, ClaimCase.RECOMMENDED)
                .ne(claim.getId() != null, ClaimCase::getId, claim.getId())
                .orderByDesc(ClaimCase::getId));
        for (ClaimCase row : archives) {
            String phenomenon = ClaimTexts.empty(row.getSymptom());
            if (phenomenon.isBlank() || categoryConflict(claim, row.getProductCategory(), row.getProductName(), phenomenon)) {
                continue;
            }
            rows.add(new RefRow("archive", row.getId(), phenomenon, row.getPurchaseDate(), row.getCustomerName(),
                    row.getProductName(), row.getRecommendation(), "", "", ""));
        }
        return rows;
    }

    /** 关键词抽取会把「产品-不香、不好吃」收成「不香」。原文里有完整现象时改回来。 */
    private void keepFullPhenomenon(ClaimCase claim) {
        List<ClaimMessage> messages = messageMapper.selectList(new LambdaQueryWrapper<ClaimMessage>()
                .eq(ClaimMessage::getCaseId, claim.getId())
                .orderByAsc(ClaimMessage::getId));
        String best = ClaimTexts.empty(claim.getSymptom());
        for (ClaimMessage message : messages) {
            if (!"user".equals(message.getRoleName())) {
                continue;
            }
            String labeled = ClaimTexts.labeledPhenomenon(message.getContent());
            if (labeled.length() > best.length()) {
                best = labeled;
            }
        }
        if (!best.equals(ClaimTexts.empty(claim.getSymptom()))) {
            claim.setSymptom(ClaimTexts.clip(best, 255));
        }
    }

    private void note(Consumer<String> progress, String text) {
        if (progress == null || ClaimTexts.blank(text)) {
            return;
        }
        try {
            progress.accept(text);
        } catch (Exception ex) {
            log.warn("理赔进度消息发送失败: {}", ex.getMessage());
        }
    }

    /** 新投诉原文：用户自己发来的话，不含机器人追问。 */
    private String complaintOriginal(ClaimCase claim) {
        List<ClaimMessage> messages = messageMapper.selectList(new LambdaQueryWrapper<ClaimMessage>()
                .eq(ClaimMessage::getCaseId, claim.getId())
                .orderByAsc(ClaimMessage::getId));
        StringBuilder text = new StringBuilder();
        boolean advised = false;
        for (ClaimMessage message : messages) {
            String content = ClaimTexts.empty(message.getContent());
            if (!advised && "bot".equals(message.getRoleName()) && content.contains("综合建议")) {
                advised = true;
            }
            if (!"user".equals(message.getRoleName()) || advised) {
                continue;
            }
            if (content.isBlank() || content.startsWith("已发送证据")) {
                continue;
            }
            if (!text.isEmpty()) {
                text.append("\n");
            }
            text.append(content);
        }
        String symptom = ClaimTexts.empty(claim.getSymptom());
        if (!symptom.isBlank()) {
            return "现象：" + symptom + (text.isEmpty() ? "" : "\n投诉原文：\n" + text);
        }
        return text.toString();
    }

    /** 历史案例的现象原文。没有简述时用投诉内容。 */
    private String phenomenonOriginal(ClaimHistoryCase row) {
        String brief = ClaimTexts.empty(row.getSymptomBrief());
        if (!brief.isBlank()) {
            return brief;
        }
        return ClaimTexts.clip(ClaimTexts.empty(row.getComplaintContent()), 180);
    }

    /** 肉类和蔬菜坏果不是同一现象，不送去 NLI。 */
    private boolean categoryConflict(ClaimCase claim, String productCategory, String productName, String phenomenon) {
        String brief = ClaimTexts.empty(phenomenon);
        String claimSide = ClaimTexts.empty(claim.getProductCategory()) + ClaimTexts.empty(claim.getProductName()) + ClaimTexts.empty(claim.getSymptom());
        String rowSide = ClaimTexts.empty(productCategory) + ClaimTexts.empty(productName) + brief;
        boolean claimMeat = ClaimTexts.meatText(claimSide) && !ClaimTexts.produceText(claimSide);
        boolean rowProduce = ClaimTexts.produceText(rowSide) || brief.contains("坏果");
        boolean rowMeat = ClaimTexts.meatText(rowSide);
        if (claimMeat && rowProduce && !rowMeat) {
            return true;
        }
        return ClaimTexts.produceText(claimSide) && !ClaimTexts.meatText(claimSide) && rowMeat && !ClaimTexts.produceText(rowSide);
    }

    private boolean newCustomer(ClaimCase claim) {
        return ClaimTexts.empty(claim.getCustomerType()).contains("新");
    }

    private void rememberNewCustomer(ClaimCase claim) {
        if (newCustomer(claim) && ClaimTexts.blank(claim.getConsumeSummary())) {
            claim.setConsumeSummary("新客");
        }
    }

    /** 只用已经落库的投诉事实匹配流程，不把机器人提问里的举例算进去。 */
    private String complaintBlob(ClaimCase claim) {
        return String.join("\n",
                ClaimTexts.empty(claim.getSymptom()),
                ClaimTexts.empty(claim.getProductName()),
                ClaimTexts.empty(claim.getCookingMethod()),
                ClaimTexts.empty(claim.getLogisticsSummary()),
                ClaimTexts.empty(claim.getConsumeSummary()));
    }

    private boolean filled(ClaimCase claim, String slot) {
        if (ClaimTexts.skipped(claim.getSkippedSlots(), slot)) {
            return true;
        }
        return switch (slot) {
            case "customerPhone" -> !ClaimTexts.blank(claim.getCustomerPhone());
            case "customerName" -> !ClaimTexts.blank(claim.getCustomerName());
            case "storeName" -> !ClaimTexts.blank(claim.getStoreName());
            case "productName" -> !ClaimTexts.blank(claim.getProductName());
            case "symptom" -> !ClaimTexts.blank(claim.getSymptom());
            case "customerDemand" -> !ClaimTexts.blank(claim.getCustomerDemand());
            case "customerType" -> !ClaimTexts.blank(claim.getCustomerType());
            case "consumeSummary" -> !ClaimTexts.blank(claim.getConsumeSummary());
            case "cookingMethod" -> !ClaimTexts.blank(claim.getCookingMethod());
            case "logisticsSummary" -> !ClaimTexts.blank(claim.getLogisticsSummary());
            case "evidence" -> evidenceMapper.selectCount(new LambdaQueryWrapper<ClaimEvidence>().eq(ClaimEvidence::getCaseId, claim.getId())) > 0;
            default -> true;
        };
    }

    private boolean needCooking(ClaimCase claim) {
        String code = symptomCode(claim);
        return code.startsWith("product.smell") || code.startsWith("product.fat") || code.startsWith("product.tough")
                || code.startsWith("product.bland") || code.startsWith("veg.taste");
    }

    private boolean needLogistics(ClaimCase claim) {
        String code = symptomCode(claim);
        return code.startsWith("logistics") || code.startsWith("service.origin");
    }

    private boolean needEvidence(ClaimCase claim) {
        String code = symptomCode(claim);
        return code.startsWith("product.fat") || code.startsWith("product.weight") || code.startsWith("product.color")
                || code.startsWith("product.foreign") || code.startsWith("veg") || code.startsWith("logistics");
    }

    private String symptomCode(ClaimCase claim) {
        if (!ClaimTexts.blank(claim.getSymptomCode())) {
            return claim.getSymptomCode();
        }
        ClaimSopNode node = sopService.matchSymptom(ClaimTexts.empty(claim.getProductCategory()) + "\n"
                + ClaimTexts.empty(claim.getProductName()) + "\n" + ClaimTexts.empty(claim.getSymptom()));
        if (node != null) {
            claim.setSymptomCode(node.getNodeCode());
            return node.getNodeCode();
        }
        return "";
    }

    /** 收集过程中就把现象大类和产品分组写进档案，后面中断或出建议都能接着用。 */
    private void rememberClassification(ClaimCase claim) {
        if (ClaimTexts.blank(claim.getSymptom()) && ClaimTexts.blank(claim.getProductName())) {
            return;
        }
        claim.setSymptomCategory(ClaimSymptomCategory.classify(claim.getSymptom(), claim.getProductName(),
                claim.getProductCategory(), "", claim.getLogisticsSummary()));
        claim.setProductGroup(ClaimProductGroup.of(claim.getProductName(), claim.getProductCategory(), claim.getSymptom()));
    }

    private void fillCategory(ClaimCase claim) {
        if (!ClaimTexts.blank(claim.getProductCategory()) || ClaimTexts.blank(claim.getProductName())) {
            return;
        }
        String name = claim.getProductName();
        if (name.contains("蔬") || name.contains("瓜") || name.contains("茄") || name.contains("菜")) {
            claim.setProductCategory("蔬菜");
        } else if (name.contains("牛")) {
            claim.setProductCategory("牛肉");
        } else if (name.contains("羊")) {
            claim.setProductCategory("羊肉");
        }
    }

    private String collectedLine(ClaimCase claim) {
        List<String> parts = new ArrayList<>();
        add(parts, "顾客", claim.getCustomerName());
        add(parts, "电话", claim.getCustomerPhone());
        add(parts, "门店", claim.getStoreName());
        add(parts, "产品", claim.getProductName());
        add(parts, "现象", claim.getSymptom());
        add(parts, "购买时间", claim.getPurchaseDate());
        add(parts, "诉求", claim.getCustomerDemand());
        add(parts, "客群", claim.getCustomerType());
        if (parts.isEmpty()) {
            return "";
        }
        return "已记录：" + String.join("，", parts) + "。\n";
    }

    private void add(List<String> parts, String label, String value) {
        if (!ClaimTexts.blank(value)) {
            parts.add(label + " " + value);
        }
    }

    private String dialogue(Long caseId) {
        List<ClaimMessage> messages = messageMapper.selectList(new LambdaQueryWrapper<ClaimMessage>()
                .eq(ClaimMessage::getCaseId, caseId)
                .orderByAsc(ClaimMessage::getId));
        StringBuilder text = new StringBuilder();
        for (ClaimMessage message : messages) {
            text.append("user".equals(message.getRoleName()) ? "用户：" : "机器人：")
                    .append(ClaimTexts.empty(message.getContent()))
                    .append("\n");
        }
        return text.toString();
    }

    private String snapshot(ClaimCase claim) {
        return "姓名" + ClaimTexts.empty(claim.getCustomerName())
                + " 电话" + ClaimTexts.empty(claim.getCustomerPhone())
                + " 地址" + ClaimTexts.empty(claim.getCustomerAddress())
                + " 会员" + ClaimTexts.empty(claim.getMemberNo())
                + " 客群" + ClaimTexts.empty(claim.getCustomerType())
                + " 消费" + ClaimTexts.empty(claim.getConsumeSummary())
                + " 分类" + ClaimTexts.empty(claim.getProductCategory())
                + " 产品" + ClaimTexts.empty(claim.getProductName())
                + " 规格" + ClaimTexts.empty(claim.getProductSpec())
                + " 门店" + ClaimTexts.empty(claim.getStoreName())
                + " 购买日" + ClaimTexts.empty(claim.getPurchaseDate())
                + " 订单" + ClaimTexts.empty(claim.getOrderNo())
                + " 物流" + ClaimTexts.empty(claim.getLogisticsNo()) + " " + ClaimTexts.empty(claim.getLogisticsSummary())
                + " 现象" + ClaimTexts.empty(claim.getSymptom())
                + " 烹饪" + ClaimTexts.empty(claim.getCookingMethod())
                + " 诉求" + ClaimTexts.empty(claim.getCustomerDemand());
    }

    private void saveMessage(Long caseId, String role, String type, String content) {
        ClaimMessage message = new ClaimMessage();
        message.setCaseId(caseId);
        message.setRoleName(role);
        message.setMsgType(type);
        message.setContent(content);
        messageMapper.insert(message);
    }

    private String nameOf(String text) {
        return ClaimTexts.customerNameOf(text);
    }

    private String storeOf(String text) {
        return ClaimTexts.storeNameOf(text);
    }

    private String productOf(String text) {
        return ClaimTexts.productNameOf(text);
    }

    private String symptomOf(String text) {
        String labeled = ClaimTexts.labeledPhenomenon(text);
        List<String> hits = new ArrayList<>();
        if (text.contains("羊") && (text.contains("太硬") || text.contains("很硬") || text.contains("硬了"))) {
            hits.add("羊肉太硬");
        } else if (text.contains("牛") && (text.contains("太硬") || text.contains("很硬") || text.contains("硬了"))) {
            hits.add("牛肉太硬");
        } else {
            addSymptom(hits, text, "太硬", "太硬", "很硬", "硬了");
        }
        addSymptom(hits, text, "肉老", "肉老", "口感老", "柴", "嚼不动", "咬不动");
        addSymptom(hits, text, "肉太肥", "太肥", "肥瘦", "油大");
        addSymptom(hits, text, "膻味", "膻", "腥");
        addSymptom(hits, text, "货品不够", "货品不够", "漏装", "少发", "少送", "漏货", "少配");
        addSymptom(hits, text, "缺斤", "缺斤", "少两", "不够秤", "分量不够");
        addSymptom(hits, text, "异物", "异物", "头发", "塑料", "虫子");
        if (ClaimTexts.meatText(text) && !ClaimTexts.produceText(text)
                && ClaimTexts.spoilageText(text) && !text.contains("开化")) {
            hits.add("肉坏了");
        }
        addSymptom(hits, text, "颜色发黑", "发黑", "不新鲜", "变色");
        if (!ClaimTexts.meatText(text) || ClaimTexts.produceText(text)) {
            addSymptom(hits, text, "坏果", "坏果", "腐烂", "烂了");
        }
        addSymptom(hits, text, "开化", "开化");
        addSymptom(hits, text, "发货地不满", "发货地", "不是新疆");
        addSymptom(hits, text, "未收到", "丢失", "没收到", "未送到");
        addSymptom(hits, text, "不香", "不香", "没味", "怪味");
        addSymptom(hits, text, "不好吃", "不好吃");
        if (labeled.isBlank()) {
            return String.join("、", hits);
        }
        StringBuilder merged = new StringBuilder(labeled);
        for (String hit : hits) {
            if (!labeled.contains(hit)) {
                merged.append('、').append(hit);
            }
        }
        return merged.toString();
    }

    private void addSymptom(List<String> hits, String text, String label, String... words) {
        for (String word : words) {
            if (text.contains(word)) {
                hits.add(label);
                return;
            }
        }
    }

    private String demandOf(String text) {
        if (text.contains("退款")) {
            return "退款";
        }
        if (text.contains("补发") || text.contains("重发")) {
            return "补发";
        }
        if (text.contains("换货")) {
            return "换货";
        }
        if (text.contains("索赔") || text.contains("赔偿")) {
            return "索赔";
        }
        return "";
    }

    private String cookingOf(String text) {
        for (String method : List.of("红烧", "清炖", "火锅", "水煮", "煎", "烤", "蒸", "微波炉", "炖")) {
            if (text.contains(method)) {
                return method;
            }
        }
        return "";
    }

    private String consumeOf(String text) {
        if (text.contains("没买过") || text.contains("没有买过")) {
            return "没买过同款";
        }
        if (text.contains("经常买") || text.contains("一直买")) {
            return "经常买";
        }
        if (text.contains("第一次")) {
            return "第一次";
        }
        int at = text.indexOf("买过");
        if (at < 0) {
            return "";
        }
        int end = Math.min(text.length(), at + 8);
        return text.substring(at, end);
    }

    private String logisticsOf(String text) {
        List<String> hits = new ArrayList<>();
        for (String word : List.of("开化", "破损", "超时", "丢件", "未送达")) {
            if (text.contains(word)) {
                hits.add(word);
            }
        }
        Matcher waybill = Pattern.compile("SF\\d{8,}").matcher(text);
        if (waybill.find()) {
            hits.add(waybill.group());
        }
        return String.join("、", hits);
    }

    private String customerType(String text) {
        if (text.contains("老客") || text.contains("老顾客") || text.contains("老会员")) {
            return "老客";
        }
        if (text.contains("新客") || text.contains("新顾客") || text.contains("第一次买")) {
            return "新客";
        }
        return "";
    }

    private void setPhone(ClaimCase claim, String value) {
        setIfBlank(claim::getCustomerPhone, claim::setCustomerPhone, ClaimTexts.clip(value, 64));
    }

    private String appendFileErrors(String reply, List<ClaimFile> files) {
        if (files == null || files.isEmpty()) {
            return reply;
        }
        String errors = files.stream()
                .map(ClaimFile::error)
                .filter(error -> !ClaimTexts.blank(error))
                .distinct()
                .reduce((a, b) -> a + "\n" + b)
                .orElse("");
        return errors.isBlank() ? reply : errors + "\n" + reply;
    }

    private void setIfBlank(Getter getter, Setter setter, String value) {
        if (ClaimTexts.blank(getter.get()) && !ClaimTexts.blank(value) && !"未知".equals(value)) {
            setter.set(ClaimTexts.clip(value, 500));
        }
    }

    private String json(JsonNode node, String field) {
        JsonNode value = node.get(field);
        return value == null || value.isNull() ? "" : value.asText("").trim();
    }

    private JsonNode readJson(String raw) {
        if (ClaimTexts.blank(raw)) {
            return null;
        }
        int start = raw.indexOf('{');
        int end = raw.lastIndexOf('}');
        if (start < 0 || end <= start) {
            return null;
        }
        try {
            return objectMapper.readTree(raw.substring(start, end + 1));
        } catch (Exception ex) {
            return null;
        }
    }

    private record RefRow(String source, long id, String phenomenon, String date, String customerName, String productName,
                          String opinion, String judgment, String resultText, String adminResult) {
    }

    private record Ranked(RefRow row, double similarity) {
    }

    private record HistoryMatches(List<Ranked> actionable, List<Ranked> special, List<Ranked> similar, boolean judged,
                                  String category, String productGroup, boolean sameIssueWidened) {
        String ids() {
            StringBuilder text = new StringBuilder();
            appendIds(text, actionable);
            appendIds(text, special);
            appendIds(text, similar);
            return text.toString();
        }

        private static void appendIds(StringBuilder text, List<Ranked> rows) {
            for (Ranked item : rows) {
                if (!"history".equals(item.row.source())) {
                    continue;
                }
                String id = String.valueOf(item.row.id());
                if (text.length() + id.length() + 1 > 1900) {
                    return;
                }
                if (!text.isEmpty()) {
                    text.append(',');
                }
                text.append(id);
            }
        }
    }

    @FunctionalInterface
    private interface Getter {
        String get();
    }

    @FunctionalInterface
    private interface Setter {
        void set(String value);
    }

}
