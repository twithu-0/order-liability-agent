package com.twithu.orderliabilityagent.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.twithu.orderliabilityagent.entity.MqConsumeRecord;
import org.apache.ibatis.annotations.Mapper;

/**
 * MQ 消费幂等记录 Mapper（B4）。
 * 防重依赖唯一键 uk_biz_group(biz_key, consumer_group)：重复插入抛 DuplicateKeyException，调用方按幂等跳过。
 */
@Mapper
public interface MqConsumeRecordMapper extends BaseMapper<MqConsumeRecord> {
}