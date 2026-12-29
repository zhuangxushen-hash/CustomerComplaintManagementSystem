package com.tencent.dto.finance;

/** 单条会话存档解密结果（对应 chatdata 数组元素）。 */
public record FinanceArchiveDecryptedItem(
        long seq,
        String msgid,
        String plaintextJson,
        /** 非空表示本条解密失败原因 */
        String decryptError
) {}
