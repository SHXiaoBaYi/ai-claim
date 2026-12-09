package com.base.admin.claim;

import com.base.admin.claim.support.ClaimTexts;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ClaimFactParseTest {

    @Test
    void splitsTheOpeningComplaintSentence() {
        String text = "顾客张三反馈上周在克西路店买的羊肉太硬了";
        LocalDate today = LocalDate.of(2026, 11, 11);
        assertEquals("张三", ClaimTexts.customerNameOf(text));
        assertEquals("克西路店", ClaimTexts.storeNameOf(text));
        assertEquals("羊肉", ClaimTexts.productNameOf(text));
        assertEquals("2026-11-02～2026-11-08", ClaimTexts.purchaseDateOf(text, today));
        assertFalse(ClaimTexts.isAbortPhrase(text));
    }

    @Test
    void treatsShortDissentAsAdviceChatAndLeavesNewComplaintsAlone() {
        assertTrue(ClaimTexts.isAdviceDissent("不满意"));
        assertTrue(ClaimTexts.isAdviceDissent("不满意，不要写十倍，改成补发"));
        assertTrue(ClaimTexts.isAdviceRevision("部分修改"));
        assertTrue(ClaimTexts.isAdviceRevision("把具体方案改成只补发"));
        assertTrue(ClaimTexts.isAdviceRevision("重新再给一条建议"));
        assertTrue(ClaimTexts.isAdviceRevision("重新在给一条建议"));
        assertTrue(ClaimTexts.isUserPlan("方案改成补发两斤"));
        assertTrue(ClaimTexts.isUserPlan("就按退款200"));
        assertFalse(ClaimTexts.isUserPlan("重新再给一条建议"));
        assertFalse(ClaimTexts.isBareAdviceRevision("重新再给一条建议"));
        assertTrue(ClaimTexts.isBareAdviceDissent("不满意"));
        assertTrue(ClaimTexts.isBareAdviceRevision("部分修改"));
        assertFalse(ClaimTexts.isBareAdviceDissent("不满意，不要写十倍"));
        assertFalse(ClaimTexts.isBareAdviceRevision("把具体方案改成只补发"));
        assertFalse(ClaimTexts.isAdviceDissent("顾客张三反馈上周在克西路店买的羊肉太硬了"));
        assertFalse(ClaimTexts.isAdviceRevision("顾客要求改成退款，上周在京东买的牛肉坏了"));
        assertFalse(ClaimTexts.isAdviceDissent("新投诉"));
    }

    @Test
    void opensNewArchiveForStructuredComplaintsAndDifferentBuyers() {
        String meng = "1.购买人：孟女士13579418608 2.购买店铺：河北路店 3.购买时间：2026-11-27 4.购买产品：牛肉卷2盒 5.反馈点：有一盒异味";
        String liu = "1.收件人：刘俊华，17200913126-5637 地址：江苏省无锡市 2.购买店铺：天猫 3.购买产品：牛排 4.反馈点：漏气";
        String revise = "不满意，重新再给一条建议";
        assertTrue(ClaimTexts.looksLikeNewComplaint(meng));
        assertTrue(ClaimTexts.looksLikeNewComplaint(liu));
        assertFalse(ClaimTexts.looksLikeNewComplaint(revise));
        assertFalse(ClaimTexts.looksLikeNewComplaint("不满意"));
        assertEquals("孟女士", ClaimTexts.partyNameOf(meng));
        assertEquals("刘俊华", ClaimTexts.partyNameOf(liu));
        assertTrue(ClaimTexts.isDifferentComplaintParty(meng, "陈女士", "13899889069"));
        assertTrue(ClaimTexts.isDifferentComplaintParty(liu, "陈女士", "13899889069"));
        assertFalse(ClaimTexts.isDifferentComplaintParty(
                "1.购买人：陈女士13899889069 2.购买店铺：青年路店", "陈女士", "13899889069"));
    }

    @Test
    void recognizesAbortAndIgnoresGreeting() {
        assertTrue(ClaimTexts.isAbortPhrase("不投诉了"));
        assertTrue(ClaimTexts.isAbortPhrase("中断投诉"));
        assertTrue(ClaimTexts.isAbortPhrase("结束本单"));
        assertFalse(ClaimTexts.isAbortPhrase("你好"));
        assertFalse(ClaimTexts.isAbortPhrase("新投诉"));
        assertEquals("", ClaimTexts.customerNameOf("你好"));
        assertEquals("", ClaimTexts.productNameOf("你好"));
    }

    @Test
    void recognizesHistoryListAndFollowCaseCommands() {
        assertTrue(ClaimTexts.isHistoryListPhrase("我的档案"));
        assertTrue(ClaimTexts.isHistoryListPhrase("历史记录"));
        assertFalse(ClaimTexts.isHistoryListPhrase("顾客张三反馈羊肉太硬"));
        assertEquals(49L, ClaimTexts.parseFollowCaseId("追问 #49"));
        assertEquals(12L, ClaimTexts.parseFollowCaseId("继续12"));
        assertNull(ClaimTexts.parseFollowCaseId("顾客张三反馈"));
        assertTrue(ClaimTexts.dtmdMessage("结束本单").startsWith("dtmd://dingtalkclient/sendMessage?content="));
    }

    @Test
    void keepsComplaintYearWithTheSourceFile() {
        assertEquals("2025-12-13", ClaimTexts.forceYear("2026-12-13", "2025"));
        assertEquals("2025-08-24", ClaimTexts.forceYear("2025-08-24", "2025"));
        assertEquals("2024-03-01", ClaimTexts.forceYear("2025-03-01", "2024"));
        assertEquals("", ClaimTexts.forceYear("", "2025"));
    }

    @Test
    void scoresBidirectionalEntailmentAndSkipsNoClaimWording() {
        assertEquals(0.93, ClaimTexts.bidirectionalEquivalence("entailment", 0.96, "蕴含", 0.93));
        assertEquals(0.85, ClaimTexts.bidirectionalEquivalence("entailment", 0.96, "entailment", 0.85));
        assertEquals(0.89, ClaimTexts.bidirectionalEquivalence("entailment", 0.97, "neutral", 0.4));
        assertEquals(0, ClaimTexts.bidirectionalEquivalence("entailment", 0.99, "contradiction", 0.9));
        assertEquals(0, ClaimTexts.bidirectionalEquivalence("neutral", 0.6, "neutral", 0.6));
        assertTrue(ClaimTexts.noClaimOutcome("不做处理"));
        assertTrue(ClaimTexts.noClaimOutcome("核实后无需理赔"));
        assertFalse(ClaimTexts.noClaimOutcome("追责处理"));
        assertEquals("产品-不香、不好吃", ClaimTexts.labeledPhenomenon("产品-不香、不好吃"));
        assertEquals("产品-不香、不好吃", ClaimTexts.labeledPhenomenon("顾客反馈产品-不香、不好吃，要求补发"));
        assertTrue(ClaimTexts.samePhenomenon("不香、不好吃", "产品-不香、不好吃"));
        assertFalse(ClaimTexts.samePhenomenon("不香", "产品-不香、不好吃"));
        assertTrue(ClaimTexts.containsPhenomenon("原话：产品-不香、不好吃", "产品-不香、不好吃"));
        assertFalse(ClaimTexts.containsPhenomenon("只说了不香", "产品-不香、不好吃"));
        assertEquals("正在对照历史案例\n██████████░░░░░░░░░░ 50%", ClaimTexts.progressBar("正在对照历史案例", 1, 2));
        assertTrue(ClaimTexts.progressBar("正在对照历史案例", 0, 4).endsWith("0%"));
        assertTrue(ClaimTexts.progressBar("正在对照历史案例", 4, 4).endsWith("100%"));
    }
}
