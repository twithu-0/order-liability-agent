package com.twithu.orderliabilityagent.core.guard;

import com.twithu.orderliabilityagent.core.judge.guard.SpecialRulePolicy;
import com.twithu.orderliabilityagent.model.enums.Liability;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 特殊规则豁免策略单测：渠道集合 + 三条件门控。纯单元测试。
 */
class SpecialRulePolicyTest {

    @Test
    void specialChannelMatching() {
        assertTrue(SpecialRulePolicy.isSpecialChannel("去哪儿"));
        assertTrue(SpecialRulePolicy.isSpecialChannel("大众点评"));
        assertTrue(SpecialRulePolicy.isSpecialChannel(" 去哪儿 "));
        assertFalse(SpecialRulePolicy.isSpecialChannel("携程"));
        assertFalse(SpecialRulePolicy.isSpecialChannel(null));
    }

    @Test
    void overrideRequiresAllThreeConditions() {
        assertTrue(SpecialRulePolicy.isOverrideApplicable("去哪儿", "CHANNEL", Liability.OURS_PRIMARY));
        assertTrue(SpecialRulePolicy.isOverrideApplicable("大众点评", "CHANNEL", Liability.OURS_PRIMARY));
    }

    @Test
    void overrideNotApplicableOutsideBoundary() {
        // 非特殊渠道
        assertFalse(SpecialRulePolicy.isOverrideApplicable("携程", "CHANNEL", Liability.OURS_PRIMARY));
        // 非 CHANNEL 跳（特殊规则只管我司与渠道不一致）
        assertFalse(SpecialRulePolicy.isOverrideApplicable("去哪儿", "SUPPLIER", Liability.OURS_PRIMARY));
        assertFalse(SpecialRulePolicy.isOverrideApplicable("去哪儿", "NONE", Liability.OURS_PRIMARY));
        assertFalse(SpecialRulePolicy.isOverrideApplicable("去哪儿", "EVIDENCE_GAP", Liability.OURS_PRIMARY));
        // 判成渠道主责不豁免
        assertFalse(SpecialRulePolicy.isOverrideApplicable("去哪儿", "CHANNEL", Liability.CHANNEL_PRIMARY));
        assertFalse(SpecialRulePolicy.isOverrideApplicable(null, "CHANNEL", Liability.OURS_PRIMARY));
    }
}
