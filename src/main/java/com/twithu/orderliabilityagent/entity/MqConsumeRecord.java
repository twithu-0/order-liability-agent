package com.twithu.orderliabilityagent.entity;

import com.baomidou.mybatisplus.annotation.FieldStrategy;
import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.io.Serial;
import java.io.Serializable;
import java.time.LocalDateTime;

/**
 * MQ 消费幂等记录（B4）。
 * 业务键 + 消费者组唯一：消费开始先插记录，插成功才干活；唯一键冲突说明处理过，直接幂等跳过。
 * 插记录与业务落库同一事务：业务失败记录一起回滚，重投可重新插入，不会出现"记录在、活没干"的死局。
 * 幂等键用业务键（如 sessionId_TRACE）而非 msgId：生产者重发时 msgId 会变，业务键不会。
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@TableName("t_mq_consume_record")
public class MqConsumeRecord implements Serializable {

    @Serial
    private static final long serialVersionUID = 1L;

    /** 自增主键 */
    @TableId(type = IdType.AUTO)
    private Long id;

    /** 业务键，如 sessionId_TRACE */
    private String bizKey;

    /** 消费者组名 */
    private String consumerGroup;

    /** 首次消费时间，由 DB 默认值维护 */
    @TableField(insertStrategy = FieldStrategy.NEVER, updateStrategy = FieldStrategy.NEVER)
    private LocalDateTime createTime;
}