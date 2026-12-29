package com.tencent.dto.finance;

import com.tencent.wework.Finance;

import java.util.List;

/**
 * JNI {@link Finance#GetChatData} 拉取并解密后的结果。
 *
 * @param vendorChatdataMaxSeq 本次响应根下 {@code chatdata} 数组里各条消息的 {@code seq} 最大值（腾讯返回值拼出的游标，
 *                             下次 {@link Finance#GetChatData} 入参应用该值）；无 {@code chatdata} 或解析失败时为 {@code -1}，
 *                             调用方不得用它覆盖本地 seq 文件。
 */
public record FinanceArchivePullResponse(
        boolean ok,
        String errorMessage,
        String rawChatDataSlice,
        int decryptedCount,
        List<FinanceArchiveDecryptedItem> messages,
        long vendorChatdataMaxSeq
) {
    public static FinanceArchivePullResponse failure(String message) {
        return new FinanceArchivePullResponse(false, message, null, 0, List.of(), -1L);
    }
}
