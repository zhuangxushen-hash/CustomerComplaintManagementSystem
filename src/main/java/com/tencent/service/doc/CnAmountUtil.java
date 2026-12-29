package com.tencent.service.doc;

import java.math.BigDecimal;
import java.math.RoundingMode;

/**
 * 人民币金额转中文大写（律师函、起诉状等正式文书用）。
 *
 * <p>示例：380000 → 叁拾捌万元整；380000.56 → 叁拾捌万元伍角陆分；
 * 100005 → 壹拾万零伍元整；0.05 → 零元零伍分。</p>
 */
public final class CnAmountUtil {

    private static final char[] DIGITS = {'零', '壹', '贰', '叁', '肆', '伍', '陆', '柒', '捌', '玖'};
    private static final String[] UNITS = {"", "拾", "佰", "仟"};
    private static final String[] GROUPS = {"", "万", "亿", "万亿"};

    private CnAmountUtil() {
    }

    /**
     * 金额转大写。
     *
     * @param amount 金额，最多两位小数；负数取其绝对值并在前面加"负"
     * @return 大写金额；null 或无法解析时返回空串
     */
    public static String toCn(BigDecimal amount) {
        if (amount == null) {
            return "";
        }
        boolean negative = amount.signum() < 0;
        BigDecimal abs = amount.abs().setScale(2, RoundingMode.HALF_UP);
        // 从字符串取整数位与角分，避免 multiply(intValue) 在大额时溢出
        String plain = abs.toPlainString();
        int dot = plain.indexOf('.');
        String intPart = dot < 0 ? plain : plain.substring(0, dot);
        String fracPart = dot < 0 ? "" : plain.substring(dot + 1);
        long yuan = Long.parseLong(intPart);
        int jiao = fracPart.length() > 0 ? fracPart.charAt(0) - '0' : 0;
        int fen = fracPart.length() > 1 ? fracPart.charAt(1) - '0' : 0;

        StringBuilder sb = new StringBuilder();
        if (negative) {
            sb.append('负');
        }
        sb.append(intToCn(yuan)).append('元');

        if (jiao == 0 && fen == 0) {
            sb.append('整');
        } else {
            if (jiao > 0) {
                sb.append(DIGITS[jiao]).append('角');
            } else {
                sb.append('零');
            }
            if (fen > 0) {
                sb.append(DIGITS[fen]).append('分');
            }
        }
        return sb.toString();
    }

    /** 字符串金额转大写，容错空值与非法输入。 */
    public static String toCn(String amount) {
        if (amount == null || amount.isBlank()) {
            return "";
        }
        try {
            return toCn(new BigDecimal(amount.trim().replace(",", "").replace("，", "")));
        } catch (NumberFormatException e) {
            return "";
        }
    }

    /** 整数转中文（不含单位"元"）。 */
    static String intToCn(long n) {
        if (n == 0) {
            return "零";
        }
        String s = Long.toString(n);
        int pad = (4 - s.length() % 4) % 4;
        String p = "0".repeat(pad) + s;
        int groups = p.length() / 4;

        StringBuilder result = new StringBuilder();
        boolean lastGroupAllZero = false;

        for (int gi = 0; gi < groups; gi++) {
            String grp = p.substring(gi * 4, gi * 4 + 4);
            int groupUnitIdx = groups - 1 - gi;
            if (groupUnitIdx >= GROUPS.length) {
                groupUnitIdx = GROUPS.length - 1;
            }
            if ("0000".equals(grp)) {
                lastGroupAllZero = true;
                continue;
            }
            // 前面有全零组，或本组首位为 0，需补一个"零"，避免"壹亿伍"这种读法
            if (result.length() > 0 && (lastGroupAllZero || grp.charAt(0) == '0')
                    && !result.toString().endsWith("零")) {
                result.append('零');
            }
            result.append(groupToCn(grp)).append(GROUPS[groupUnitIdx]);
            lastGroupAllZero = false;
        }
        return result.toString();
    }

    /** 四位一组转中文，段内连续零读一个，末尾零不读。 */
    private static String groupToCn(String g) {
        StringBuilder sb = new StringBuilder();
        boolean zeroPending = false;
        for (int i = 0; i < 4; i++) {
            int d = g.charAt(i) - '0';
            int unitIdx = 3 - i;
            if (d == 0) {
                if (sb.length() > 0) {
                    zeroPending = true;
                }
            } else {
                if (zeroPending) {
                    sb.append('零');
                    zeroPending = false;
                }
                sb.append(DIGITS[d]).append(UNITS[unitIdx]);
            }
        }
        return sb.toString();
    }
}
