package com.base.admin.claim.support;

import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.temporal.TemporalAdjusters;
import java.time.YearMonth;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public final class ClaimTexts {

    private static final Pattern PHONE = Pattern.compile("1[3-9]\\d{9}");
    private static final Pattern LABELED_PHENOMENON = Pattern.compile("(?:服务|产品|厂库|物流|蔬菜|质量|投诉)-[^，,。；;！!？?\\n]{1,80}");
    private static final Pattern ADDRESS = Pattern.compile("[\\u4e00-\\u9fa5]{2,8}(省|自治区).{0,40}?(号|室|楼|栋|街|路|区|县|镇|园|府)");

    private ClaimTexts() {
    }

    public static String empty(String value) {
        return value == null ? "" : value.trim();
    }

    public static boolean blank(String value) {
        return value == null || value.isBlank();
    }

    public static String phoneOf(String text) {
        if (blank(text)) {
            return "";
        }
        String digits = text.replaceAll("\\D", "");
        if (digits.startsWith("86") && digits.length() >= 13) {
            digits = digits.substring(digits.length() - 11);
        }
        if (digits.length() >= 11) {
            Matcher compact = PHONE.matcher(digits);
            if (compact.find()) {
                return compact.group();
            }
        }
        Matcher matcher = PHONE.matcher(text);
        return matcher.find() ? matcher.group() : "";
    }

    public static String addressOf(String text) {
        if (blank(text)) {
            return "";
        }
        Matcher matcher = ADDRESS.matcher(text.replace("\n", ""));
        String found = matcher.find() ? matcher.group() : "";
        return found.length() > 255 ? found.substring(0, 255) : found;
    }

    public static boolean skipped(String slots, String slot) {
        if (blank(slots) || blank(slot)) {
            return false;
        }
        for (String item : slots.split(",")) {
            if (slot.equals(item.trim())) {
                return true;
            }
        }
        return false;
    }

    public static String addSkip(String slots, String slot) {
        if (skipped(slots, slot)) {
            return empty(slots);
        }
        return blank(slots) ? slot : slots + "," + slot;
    }

    public static boolean isSkipPhrase(String text) {
        String value = empty(text).replace(" ", "");
        return value.length() <= 12 && value.matches("(没有|无|不清楚|不知道|跳过|暂无|没照片|无法提供|没有照片|暂不清楚).*");
    }

    /** 用户要停掉正在录的投诉。长句里提到取消订单不算中断。 */
    public static boolean isAbortPhrase(String text) {
        String value = empty(text).replaceAll("\\s+", "");
        if (value.isEmpty() || value.length() > 16) {
            return false;
        }
        if (value.contains("新投诉") || value.contains("再录")) {
            return false;
        }
        return value.matches(".*(不投诉了|取消投诉|中断投诉|终止投诉|停止投诉|结束投诉|结束本单|关闭本单|不录了|先不录|别录了|不用录|不弄了|不做了|不处理了|先算了).*")
                || value.matches("^(取消|中断|终止|停止|结束|算了|不用了|罢了|取消吧|结束吧|停止吧|算了吧|结束本单|关闭本单)$");
    }

    /** 用户要看自己跟理赔机器人聊过的档案列表（钉钉单聊不能开侧边栏，只能在会话里发列表）。 */
    public static boolean isHistoryListPhrase(String text) {
        String value = empty(text).replaceAll("\\s+", "");
        if (value.isEmpty() || value.length() > 24) {
            return false;
        }
        return value.matches(".*(我的档案|历史档案|过往档案|历史记录|聊天记录|过往投诉|历史投诉|我的投诉|查看档案).*")
                || value.matches("^(档案|历史|记录)$");
    }

    /**
     * 解析「追问 #49」「继续 49」「打开档案49」。
     * 点会话内按钮会回传这类短句。
     */
    public static Long parseFollowCaseId(String text) {
        String value = empty(text).replaceAll("\\s+", "");
        if (value.isEmpty() || value.length() > 32) {
            return null;
        }
        java.util.regex.Matcher matcher = java.util.regex.Pattern
                .compile("^(?:追问|继续|打开档案|档案)[#＃:]?(\\d{1,12})$")
                .matcher(value);
        if (!matcher.matches()) {
            return null;
        }
        try {
            return Long.parseLong(matcher.group(1));
        } catch (NumberFormatException ex) {
            return null;
        }
    }

    /** 钉钉 actionCard 会话内回调：点按钮等于用户发这句话。 */
    public static String dtmdMessage(String content) {
        String value = empty(content);
        if (value.isBlank()) {
            return "";
        }
        try {
            String encoded = java.net.URLEncoder.encode(value, java.nio.charset.StandardCharsets.UTF_8)
                    .replace("+", "%20");
            return "dtmd://dingtalkclient/sendMessage?content=" + encoded;
        } catch (Exception ex) {
            return "dtmd://dingtalkclient/sendMessage?content=" + value;
        }
    }

    /**
     * 用户在说这条综合建议不行，不是在报一笔新投诉。
     * 短句里的「不满意」算；超过 24 字必须点到建议、方案或改法。
     */
    public static boolean isAdviceDissent(String text) {
        String value = empty(text).replaceAll("\\s+", "");
        if (value.isEmpty() || value.length() > 80) {
            return false;
        }
        if (value.contains("新投诉") || value.contains("再录")) {
            return false;
        }
        boolean dissent = value.contains("不满意") || value.contains("不认可") || value.contains("不采纳")
                || value.contains("不合适") || value.contains("重出") || value.contains("重新出")
                || value.contains("再出一版") || value.contains("换一版") || value.contains("换个方案")
                || value.contains("这个不行") || value.contains("这条不行") || value.contains("建议不行")
                || value.contains("方案不行") || value.contains("不太行");
        if (!dissent && value.matches("^(不行|不行啊|不行吧|不好)$")) {
            dissent = true;
        }
        if (!dissent) {
            return false;
        }
        if (value.length() <= 24) {
            return true;
        }
        return value.contains("建议") || value.contains("方案") || value.contains("这条") || value.contains("重出")
                || value.contains("话术") || value.contains("赔偿") || value.contains("补发") || value.contains("十倍")
                || value.contains("退款") || value.contains("换货");
    }

    /** 只表示不满意，还没说要改哪里。 */
    public static boolean isBareAdviceDissent(String text) {
        String value = empty(text).replaceAll("[\\s。！!？?，,、~～]", "");
        return value.matches("^(不满意|不太满意|不认可|不采纳|不合适|不行|不行啊|不行吧|不好|不太行|重出|重新出|再出|再出一版|换一版|换个方案|这个不行|这条不行|建议不行|方案不行)$");
    }

    /**
     * 用户在改当前这条综合建议：不满意，或直接说改哪里。
     * 「改成」必须对着建议、方案、话术，或以改/把开头，避免把新投诉收进来。
     */
    public static boolean isAdviceRevision(String text) {
        if (isAdviceDissent(text) || isBareAdviceRevision(text) || asksAnotherAdvice(text)) {
            return true;
        }
        String value = empty(text).replaceAll("\\s+", "");
        if (value.isEmpty() || value.length() > 80) {
            return false;
        }
        if (value.contains("新投诉") || value.contains("再录")) {
            return false;
        }
        boolean edit = value.contains("部分修改") || value.contains("改一下") || value.contains("修改一下")
                || value.contains("调整一下") || value.contains("改成") || value.contains("改为")
                || value.contains("改方案") || value.contains("改话术");
        if (!edit) {
            return false;
        }
        boolean aboutAdvice = value.contains("建议") || value.contains("方案") || value.contains("话术")
                || value.contains("事件性质") || value.contains("行动步骤") || value.contains("这条");
        boolean leadsWithEdit = value.startsWith("改") || value.startsWith("把") || value.startsWith("部分")
                || value.startsWith("话术") || value.startsWith("方案") || value.startsWith("事件")
                || value.startsWith("行动") || value.startsWith("调整");
        return aboutAdvice || leadsWithEdit;
    }

    /**
     * 还是这一单，只是要再出一条综合建议。
     * 「重新在给」按「重新再给」认，避免打字把再写成在之后被当成新投诉。
     */
    public static boolean asksAnotherAdvice(String text) {
        String value = empty(text).replaceAll("\\s+", "");
        if (value.isEmpty() || value.length() > 40) {
            return false;
        }
        if (value.contains("新投诉") || value.contains("再录")) {
            return false;
        }
        String normalized = value.replace("重新在", "重新再");
        boolean asksAgain = normalized.contains("再给") || normalized.contains("再来") || normalized.contains("再出")
                || normalized.contains("重新给") || normalized.contains("换一") || normalized.contains("重新生成")
                || normalized.contains("再生成");
        if (!asksAgain) {
            return false;
        }
        return normalized.contains("建议") || normalized.contains("方案")
                || normalized.matches("^(再给一条|再来一条|再出一条|重新给一条|重新再给一条|换一条|再给一个|再来一个|重新生成一条|再生成一条)$");
    }

    /**
     * 用户已经给出要照做的处理方案，不是只要机器人再出一版。
     * 「重新再给一条建议」不算。
     */
    public static boolean isUserPlan(String text) {
        String value = empty(text).replaceAll("\\s+", "");
        if (value.isEmpty() || value.length() > 120) {
            return false;
        }
        if (value.contains("新投诉") || value.contains("再录")) {
            return false;
        }
        if (asksAnotherAdvice(text) && !value.contains("改成") && !value.contains("改为") && !value.contains("方案")) {
            return false;
        }
        boolean directs = value.contains("按我") || value.contains("按我说") || value.contains("就按")
                || value.contains("方案改成") || value.contains("方案改为") || value.contains("处理方案")
                || value.contains("按这个方案") || value.contains("照这个方案") || value.contains("按这个处理");
        if (directs) {
            return true;
        }
        boolean concrete = value.contains("改成") || value.contains("改为");
        boolean action = value.contains("补发") || value.contains("退款") || value.contains("赔偿")
                || value.contains("换货") || value.contains("补偿") || value.contains("十倍") || value.contains("赔三");
        return concrete && action && (value.contains("方案") || value.contains("建议") || value.contains("处理") || value.length() <= 40);
    }

    /** 只说要改，还没说改哪一段。 */
    public static boolean isBareAdviceRevision(String text) {
        if (isBareAdviceDissent(text)) {
            return true;
        }
        String value = empty(text).replaceAll("[\\s。！!？?，,、~～]", "");
        return value.matches("^(部分修改|改一下|修改一下|调整一下|我要改|改改|帮我改|再改一下)$");
    }

    /**
     * 这句话像一笔新投诉录入，不是在改当前建议。
     * 典型是带购买人/收件人、门店、产品等字段的整单，或明确说新投诉。
     */
    public static boolean looksLikeNewComplaint(String text) {
        String value = empty(text);
        if (value.length() < 20) {
            return false;
        }
        if (isAdviceRevision(text) || isUserPlan(text) || isAbortPhrase(text)) {
            return false;
        }
        if (value.contains("新投诉") || value.contains("新的投诉") || value.contains("再录一单")) {
            return true;
        }
        int signals = 0;
        if (value.matches("(?s).*?(购买人|收件人|订货人|收货人|顾客姓名|客户姓名).*")) {
            signals++;
        }
        if (value.contains("购买店铺") || value.contains("购买门店") || value.contains("购买时间")
                || value.contains("到货时间") || value.contains("购买产品")) {
            signals++;
        }
        if (value.contains("反馈点") || value.contains("反馈") || value.contains("投诉") || value.contains("问题")) {
            signals++;
        }
        if (!phoneOf(value).isBlank()) {
            signals++;
        }
        if (Pattern.compile("1[.、．:：]").matcher(value).find()
                && Pattern.compile("2[.、．:：]").matcher(value).find()) {
            signals++;
        }
        return signals >= 2;
    }

    /** 投诉单里的当事人：优先购买人/收件人，再退回普通姓名识别。 */
    public static String partyNameOf(String text) {
        if (blank(text)) {
            return "";
        }
        Matcher buyer = Pattern.compile("(?:购买人|收件人|订货人|收货人)[:：\\s]*([\\u4e00-\\u9fa5]{1,4}(?:先生|女士|小姐)?)")
                .matcher(text);
        if (buyer.find()) {
            return buyer.group(1);
        }
        return customerNameOf(text);
    }

    /**
     * 这句话里的顾客/电话，和当前已出建议的档案不是同一人。
     * 用来避免把另一单挂到旧档案上改建议。
     */
    public static boolean isDifferentComplaintParty(String text, String knownName, String knownPhone) {
        String phone = phoneOf(text);
        String name = partyNameOf(text);
        String known = empty(knownPhone).replaceAll("\\D", "");
        if (known.startsWith("86") && known.length() >= 13) {
            known = known.substring(known.length() - 11);
        }
        if (!blank(phone) && !blank(known) && !phone.equals(known)) {
            return true;
        }
        String left = normalizePartyName(name);
        String right = normalizePartyName(knownName);
        return !blank(left) && !blank(right) && !left.equals(right);
    }

    private static String normalizePartyName(String name) {
        String value = empty(name).replaceAll("\\s+", "");
        if (value.endsWith("先生") || value.endsWith("女士") || value.endsWith("小姐")) {
            return value.substring(0, value.length() - 2);
        }
        return value;
    }

    public static String customerNameOf(String text) {
        if (blank(text)) {
            return "";
        }
        Matcher titled = Pattern.compile("([\\u4e00-\\u9fa5]{1,4}(?:先生|女士|小姐))").matcher(text);
        if (titled.find()) {
            return titled.group(1);
        }
        Matcher labeled = Pattern.compile("(?:姓名|顾客|客户)[:：\\s]*([\\u4e00-\\u9fa5]{2,4}?)(?=反馈|反映|反应|说|投诉|表示|在|于|买|购买|，|,|。|的)").matcher(text);
        return labeled.find() ? labeled.group(1) : "";
    }

    public static String storeNameOf(String text) {
        if (blank(text)) {
            return "";
        }
        for (String store : new String[] {"京东", "天猫", "淘宝", "拼多多", "抖音", "微商城", "微信小店"}) {
            if (text.contains(store)) {
                return store;
            }
        }
        Matcher at = Pattern.compile("在([\\u4e00-\\u9fa5A-Za-z0-9]{1,12}?店)").matcher(text);
        return at.find() ? at.group(1) : "";
    }

    public static String productNameOf(String text) {
        if (blank(text)) {
            return "";
        }
        Matcher bought = Pattern.compile("(?:买的|购买的|买了|购买了)([\\u4e00-\\u9fa5A-Za-z0-9]{1,16}?)(?=太|很|不|有点|有些|发|坏|老|硬|柴|肥|缺|异|烂|臭|膻|腥|开化|变|漏|，|。|$)").matcher(text);
        return bought.find() ? bought.group(1) : "";
    }

    /** 上周按上一个自然周周一到周日。今天 2026-11-11 时，上周是 2026-11-02～2026-11-08。 */
    public static String purchaseDateOf(String text, LocalDate today) {
        if (blank(text) || today == null) {
            return "";
        }
        if (text.contains("上上周")) {
            return weekRange(today, 2);
        }
        if (text.contains("上周") || text.contains("上个星期") || text.contains("上星期")) {
            return weekRange(today, 1);
        }
        if (text.contains("本周") || text.contains("这周") || text.contains("这个星期")) {
            return weekRange(today, 0);
        }
        if (text.contains("上个月")) {
            LocalDate first = today.minusMonths(1).withDayOfMonth(1);
            return first + "～" + first.withDayOfMonth(first.lengthOfMonth());
        }
        if (text.contains("前天")) {
            return today.minusDays(2).toString();
        }
        if (text.contains("昨天")) {
            return today.minusDays(1).toString();
        }
        if (text.contains("今天")) {
            return today.toString();
        }
        return "";
    }

    private static String weekRange(LocalDate today, int weeksAgo) {
        LocalDate monday = today.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY)).minusWeeks(weeksAgo);
        return monday + "～" + monday.plusDays(6);
    }

    public static String clip(String text, int max) {
        String value = empty(text);
        return value.length() <= max ? value : value.substring(0, max);
    }

    /** 客诉表按文件年份归年。2026-12-13 在 2025 年文件里记为 2025-12-13。 */
    public static String forceYear(String value, String year) {
        String date = empty(value);
        String target = empty(year);
        if (!date.matches("\\d{4}-\\d{2}-\\d{2}") || !target.matches("\\d{4}") || date.startsWith(target + "-")) {
            return date;
        }
        int month = Integer.parseInt(date.substring(5, 7));
        int day = Integer.parseInt(date.substring(8, 10));
        if (month < 1 || month > 12) {
            return date;
        }
        int maxDay = YearMonth.of(Integer.parseInt(target), month).lengthOfMonth();
        if (day < 1) {
            return date;
        }
        if (day > maxDay) {
            day = maxDay;
        }
        return target + "-" + String.format("%02d-%02d", month, day);
    }

    /** 牛羊肉等肉品。不用单字「果」，避免「坏果」被当成水果。 */
    public static boolean meatText(String text) {
        String value = empty(text);
        return value.contains("羊") || value.contains("牛") || value.contains("肉")
                || value.contains("排骨") || value.contains("牛腩");
    }

    public static boolean produceText(String text) {
        String value = empty(text);
        return value.contains("蔬") || value.contains("水果") || value.contains("果蔬")
                || value.contains("青菜") || value.contains("有机菜") || value.contains("瓜")
                || value.contains("番茄") || value.contains("菌") || value.contains("草莓");
    }

    public static boolean spoilageText(String text) {
        String value = empty(text);
        return value.contains("坏了") || value.contains("变质") || value.contains("腐烂")
                || value.contains("烂了") || value.contains("不新鲜") || value.contains("发臭")
                || value.contains("发黑") || value.contains("肉坏了");
    }

    /** 历史结论是无需理赔或不做处理。这类案例可以对上内容，但不能当作本次处理依据。 */
    public static boolean noClaimOutcome(String... parts) {
        StringBuilder text = new StringBuilder();
        if (parts != null) {
            for (String part : parts) {
                text.append(empty(part));
            }
        }
        String value = text.toString();
        return value.contains("无需理赔") || value.contains("无需处理") || value.contains("不用处理")
                || value.contains("不做处理") || value.contains("不作处理") || value.contains("不予处理")
                || value.contains("不予理赔") || value.contains("不给予处理") || value.contains("未做处理");
    }

    /**
     * 双向 NLI 等价度。两边都是蕴含时取较小置信度；只有一边蕴含时最高 0.89；任一边矛盾则为 0。
     */
    public static double bidirectionalEquivalence(String forward, double forwardProbability, String backward, double backwardProbability) {
        String forwardLabel = nliLabel(forward);
        String backwardLabel = nliLabel(backward);
        if ("contradiction".equals(forwardLabel) || "contradiction".equals(backwardLabel)) {
            return 0;
        }
        double forwardScore = clampProbability(forwardProbability);
        double backwardScore = clampProbability(backwardProbability);
        if ("entailment".equals(forwardLabel) && "entailment".equals(backwardLabel)) {
            return Math.min(forwardScore, backwardScore);
        }
        if ("entailment".equals(forwardLabel) || "entailment".equals(backwardLabel)) {
            double oneWay = "entailment".equals(forwardLabel) ? forwardScore : backwardScore;
            return Math.min(0.89, oneWay);
        }
        return 0;
    }

    public static String nliLabel(String raw) {
        String value = empty(raw).toLowerCase(java.util.Locale.ROOT);
        if (value.contains("entail") || value.contains("蕴含") || value.equals("e")) {
            return "entailment";
        }
        if (value.contains("contradict") || value.contains("矛盾") || value.equals("c")) {
            return "contradiction";
        }
        return "neutral";
    }

    /** 同一条进度里使用的文本进度条，20 格。 */
    public static String progressBar(String title, int done, int total) {
        int safeTotal = Math.max(total, 1);
        int safeDone = Math.max(0, Math.min(done, safeTotal));
        int percent = (int) Math.round(safeDone * 100.0 / safeTotal);
        int filled = percent * 20 / 100;
        return empty(title) + "\n" + "█".repeat(filled) + "░".repeat(20 - filled) + " " + percent + "%";
    }

    /** 用户原文里的「产品-不香、不好吃」整段，顿号保留，逗号停住。 */
    public static String labeledPhenomenon(String text) {
        if (blank(text)) {
            return "";
        }
        Matcher matcher = LABELED_PHENOMENON.matcher(text);
        StringBuilder found = new StringBuilder();
        while (matcher.find()) {
            String piece = matcher.group().trim();
            if (piece.isEmpty() || found.indexOf(piece) >= 0) {
                continue;
            }
            if (!found.isEmpty()) {
                found.append('、');
            }
            found.append(piece);
        }
        return found.toString();
    }

    /** 去掉分类前缀后现象原文相同。不香 不等于 不香、不好吃。 */
    public static boolean samePhenomenon(String left, String right) {
        String a = phenomenonKey(left);
        String b = phenomenonKey(right);
        return a.length() >= 2 && a.equals(b);
    }

    /** 水份大、炒了还是出水，是同一类质量问题。血水不算。 */
    public static boolean moistureIssue(String text) {
        String value = empty(text);
        return value.contains("水份") || value.contains("水分大") || value.contains("水分多")
                || value.contains("出水") || value.contains("不紧实");
    }

    /** 投诉原文里完整出现了历史现象。短词不靠包含关系算等价。 */
    public static boolean containsPhenomenon(String complaint, String phenomenon) {
        String key = phenomenonKey(phenomenon);
        if (key.length() < 4) {
            return false;
        }
        String haystack = empty(complaint).replaceAll("\\s+", "");
        return haystack.contains(key);
    }

    private static String phenomenonKey(String text) {
        String value = empty(text).replaceAll("\\s+", "");
        int dash = value.indexOf('-');
        if (dash > 0 && dash <= 4 && dash < value.length() - 1) {
            String prefix = value.substring(0, dash);
            if (prefix.matches("服务|产品|厂库|物流|蔬菜|质量|投诉")) {
                value = value.substring(dash + 1);
            }
        }
        return value;
    }

    /** 综合建议固定四段，卡片、落库和人工修改都用这一份。 */
    public static String advice(String nature, String actions, String plan) {
        return advice(nature, actions, plan, "");
    }

    public static String advice(String nature, String actions, String plan, String script) {
        return "综合建议：\n1. 事件性质：" + empty(nature)
                + "\n2. 行动步骤：" + empty(actions)
                + "\n3. 具体方案：" + empty(plan)
                + "\n4. 给顾客的参考话术：" + empty(script);
    }

    private static double clampProbability(double value) {
        if (Double.isNaN(value) || value < 0) {
            return 0;
        }
        if (value > 1 && value <= 100) {
            value = value / 100.0;
        }
        return Math.min(1, value);
    }
}
