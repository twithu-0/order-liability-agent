package com.twithu.orderliabilityagent.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.twithu.orderliabilityagent.entity.Session;
import com.twithu.orderliabilityagent.model.dto.TraceMessage;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

@Mapper
public interface SessionMapper extends BaseMapper<Session> {

    /** 在对话锁内复查归属和在途轮次，覆盖两次首次发送同时到达的情况。 */
    @Select("""
            SELECT COUNT(*) FROM t_session WHERE chat_id = #{chatId}
              AND (user_id IS NULL OR user_id != #{userId} OR status IN ('PENDING', 'RUNNING'))
            """)
    int countBlockingTurns(@Param("chatId") String chatId, @Param("userId") Long userId);

    @Update("""
            UPDATE t_session SET status = #{status}, result = #{msg.result}, reason = #{msg.reason},
              confidence_score = #{msg.confidenceScore}, order_no = #{msg.orderNo},
              total_tokens = 0, time_cost = #{msg.latencyMs}, remark = #{remark}
            WHERE id = #{msg.sessionId} AND chat_id = #{msg.chatId} AND status = 'RUNNING'
            """)
    int finishTurn(@Param("msg") TraceMessage message, @Param("status") String status,
                   @Param("remark") String remark);

    @Update("UPDATE t_session SET result = #{result} WHERE id = #{id} AND status = 'COMPLETED'")
    int updatePresentation(@Param("id") Long id, @Param("result") String result);

    @Update("UPDATE t_session SET remark = #{remark} WHERE id = #{id}")
    int updateRemark(@Param("id") Long id, @Param("remark") String remark);

    @Update("UPDATE t_session SET total_tokens = COALESCE(total_tokens, 0) + #{extra} WHERE id = #{id}")
    int appendTokens(@Param("id") Long id, @Param("extra") long extra);

    @Update("UPDATE t_session SET status = #{to} WHERE id = #{id} AND status = #{from}")
    int casStatus(@Param("id") Long id, @Param("from") String from, @Param("to") String to);

    @Update("UPDATE t_session SET status = #{to}, total_tokens = #{totalTokens}, time_cost = #{timeCost} " +
            "WHERE id = #{id} AND status = #{from}")
    int casCompleted(@Param("id") Long id, @Param("from") String from, @Param("to") String to,
                     @Param("totalTokens") Long totalTokens, @Param("timeCost") Integer timeCost);

    @Update("UPDATE t_session SET status = #{to}, remark = #{remark} " +
            "WHERE id = #{id} AND status IN (#{from1}, #{from2})")
    int casFailed(@Param("id") Long id, @Param("from1") String from1, @Param("from2") String from2,
                  @Param("to") String to, @Param("remark") String remark);
}
