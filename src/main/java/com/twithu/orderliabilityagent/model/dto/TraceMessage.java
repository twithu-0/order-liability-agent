package com.twithu.orderliabilityagent.model.dto;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.twithu.orderliabilityagent.entity.RunTrace;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.math.BigDecimal;
import java.util.List;

/** 本地事务提交轮次、任务摘要和记忆，消费者幂等追加步骤与用量。 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@JsonIgnoreProperties(ignoreUnknown = true)
public class TraceMessage {

    private Long sessionId;
    private String chatId;
    private String orderNo;
    private boolean success;
    private String result;
    private String reason;
    private BigDecimal confidenceScore;
    private String taskSummary;
    private String errorMessage;
    private Long totalTokens;
    private Integer latencyMs;
    private String memoryInput;
    /** 仅已结案的判责退出活跃记忆。 */
    private boolean judged;
    private List<RunTrace> traces;
}
