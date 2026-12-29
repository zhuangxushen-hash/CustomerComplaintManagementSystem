package com.tencent.service.doc;

import org.junit.jupiter.api.Test;

import java.math.BigDecimal;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * 金额大写转换校验。正式文书印错金额是重大事故，这里覆盖边界。
 */
class CnAmountUtilTest {

    private void eq(String expect, String input) {
        assertEquals(expect, CnAmountUtil.toCn(input), "输入 " + input);
    }

    @Test
    void commonAmounts() {
        eq("叁拾捌万元整", "380000");
        eq("壹万元整", "10000");
        eq("壹佰元整", "100");
        eq("零元整", "0");
        eq("壹元整", "1");
    }

    @Test
    void zerosInsideNumber() {
        // 壹拾万零伍 —— 万位段后有零，必须补「零」
        eq("壹拾万零伍元整", "100005");
        // 壹仟零壹
        eq("壹仟零壹元整", "1001");
        // 壹万零壹拾
        eq("壹万零壹拾元整", "10010");
        // 壹佰零壹万 —— 百万位为 0
        eq("壹佰零壹万元整", "1010000");
    }

    @Test
    void largeNumbers() {
        eq("壹亿元整", "100000000");
        eq("壹拾亿元整", "1000000000");
        eq("壹亿零壹元整", "100000001");
        eq("壹佰贰拾叁万肆仟伍佰陆拾柒元整", "1234567");
    }

    @Test
    void decimals() {
        eq("叁拾捌万元伍角陆分", "380000.56");
        eq("叁拾捌万元伍角", "380000.50");
        eq("叁拾捌万元零伍分", "380000.05");
        eq("零元零伍分", "0.05");
        eq("壹元壹角", "1.10");
        eq("玖佰玖拾玖元玖角玖分", "999.99");
    }

    @Test
    void roundingAndTolerance() {
        // 三位小数四舍五入到分
        assertEquals("壹元贰角叁分", CnAmountUtil.toCn(new BigDecimal("1.234")));
        // 千分位逗号要能处理
        eq("壹佰贰拾叁万肆仟伍佰陆拾柒元整", "1,234,567");
        // 空值/非法输入返回空串，不抛异常
        assertEquals("", CnAmountUtil.toCn((String) null));
        assertEquals("", CnAmountUtil.toCn(""));
        assertEquals("", CnAmountUtil.toCn("abc"));
        assertEquals("", CnAmountUtil.toCn((BigDecimal) null));
    }

    @Test
    void negativeAmount() {
        eq("负壹佰元整", "-100");
    }
}
