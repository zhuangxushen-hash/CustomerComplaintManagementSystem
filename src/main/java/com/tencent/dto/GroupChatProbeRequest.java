package com.tencent.dto;

import lombok.Data;

/**
 * 调试「获取客户群详情」请求体：可手写 corpid/secret，或仅填 {@code configId} 使用已存配置中的群信息凭据。
 *
 * @see com.tencent.controller.WeWorkDebugController
 */
@Data
public class GroupChatProbeRequest {

    /** 可选：{@code wework-configs.json} 中的配置 id；若填写则优先用该配置上的 corpid、groupInfoSecret、agentId */
    private String configId;

    /** 可选：分公司主体 id（6 位）；与 configId 联用时以配置上的 branchId 为准 */
    private String branchId;

    private String corpid;

    /** 自建应用 Secret（客户联系等），与 {@code WeWorkConfig#groupInfoSecret} 同源 */
    private String groupInfoSecret;

    /** 可选；对应自建应用 AgentId */
    private String agentId;

    /**
     * 客户群 id，与会话存档消息中的 {@code roomid} 一致（文档 92122 之 {@code chat_id}）。
     */
    private String chatId;

    /**
     * 是否返回群成员名称：0 否，1 是；与企微 {@code need_name} 一致。默认 0。
     */
    private Integer needName;
}
