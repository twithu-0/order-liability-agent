package com.twithu.orderliabilityagent.entity;

import com.baomidou.mybatisplus.annotation.FieldStrategy;
import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;
import org.springframework.ai.chat.metadata.Usage;

import java.io.Serial;
import java.io.Serializable;
import java.time.LocalDateTime;
import java.util.Objects;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@TableName("t_run_trace")
@JsonIgnoreProperties(ignoreUnknown = true)
public class RunTrace implements Serializable {

    @Serial
    private static final long serialVersionUID = 1L;

    @TableId(type = IdType.AUTO)
    private Long id;

    /** 关联 t_session.id（单轮判责记录）。chat_id 是对话级 id，token 汇总须按单轮聚合，故轨迹挂主键 */
    private Long sessionId;

    private String step;

    private String tool;

    private String model;

    private Long promptTokens;

    private Long completionTokens;

    private Long totalTokens;

    /** 1: 需要记录 token，0: 不需要记录 token */
    private Integer needTokenRecord;

    /** 该步骤耗时（毫秒） */
    private Integer timeCost;

    /** 步骤摘要：命中规则数 / firstBadHop / 守卫拒绝原因等，便于回放 */
    private String detail;

    /** 创建时间，由 DB 默认值维护。DDL 列名为驼峰 createTime，需显式指定避免被映射成 create_time */
    @TableField(value = "createTime", insertStrategy = FieldStrategy.NEVER, updateStrategy = FieldStrategy.NEVER)
    private LocalDateTime createTime;

    @JsonIgnore
    public boolean isModelStep() {
        return model != null && !model.isBlank();
    }

    public static RunTrace modelTrace(String step, String model, Usage usage, long start, String detail) {
        long prompt = usage == null ? 0 : Objects.requireNonNullElse(usage.getPromptTokens(), 0);
        long completion = usage == null ? 0 : Objects.requireNonNullElse(usage.getCompletionTokens(), 0);
        long total = usage == null ? 0 : Objects.requireNonNullElse(usage.getTotalTokens(), 0);
        return RunTrace.builder().step(step).model(model == null || model.isBlank() ? "unknown" : model)
                .promptTokens(prompt).completionTokens(completion).totalTokens(total > 0 ? total : prompt + completion)
                .needTokenRecord(1).timeCost((int) (System.currentTimeMillis() - start))
                .detail(detail == null && total == 0 && prompt + completion == 0 ? "未返回用量" : detail)
                .build();
    }
}
