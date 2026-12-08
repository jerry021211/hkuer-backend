package com.hkuer.hkuer.mapper.userface;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.hkuer.hkuer.entity.PO.OutboxEvent;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.util.List;

@Mapper
public interface OutboxEventMapper extends BaseMapper<OutboxEvent> {

    @Insert("""
            INSERT INTO outbox_event
                (event_id, aggregate_type, aggregate_id, event_type, routing_key, payload,
                 status, retry_count, next_retry_at, created_at)
            VALUES (#{eventId}, #{aggregateType}, #{aggregateId}, #{eventType}, #{routingKey}, #{payload},
                    'NEW', 0, NOW(3), NOW(3))
            """)
    int insertPending(OutboxEvent event);

    @Select("""
            SELECT * FROM outbox_event
            WHERE (status IN ('NEW', 'FAILED') AND next_retry_at <= NOW(3))
               OR (status = 'PROCESSING' AND lease_until <= NOW(3))
            ORDER BY created_at, event_id LIMIT #{limit}
            """)
    List<OutboxEvent> selectReady(@Param("limit") int limit);

    // An advisory SELECT is not ownership. Only this atomic transition grants ownership.
    @Update("""
            UPDATE outbox_event
            SET status = 'PROCESSING', claim_token = #{token},
                lease_until = TIMESTAMPADD(SECOND, #{leaseSeconds}, NOW(3))
            WHERE event_id = #{id}
              AND ((status IN ('NEW', 'FAILED') AND next_retry_at <= NOW(3))
                OR (status = 'PROCESSING' AND lease_until <= NOW(3)))
            """)
    int claim(@Param("id") String id, @Param("token") String token,
              @Param("leaseSeconds") int leaseSeconds);

    @Update("""
            UPDATE outbox_event
            SET status = 'PUBLISHED', published_at = NOW(3), last_error = NULL,
                claim_token = NULL, lease_until = NULL
            WHERE event_id = #{id} AND status = 'PROCESSING'
              AND claim_token = #{token} AND lease_until > NOW(3)
            """)
    int complete(@Param("id") String id, @Param("token") String token);

    // MySQL evaluates single-table assignments left to right: calculate before incrementing.
    @Update("""
            UPDATE outbox_event
            SET status = CASE WHEN retry_count + 1 >= #{maxRetries} THEN 'FAILED' ELSE 'NEW' END,
                next_retry_at = TIMESTAMPADD(SECOND,
                    CASE WHEN retry_count + 1 >= #{maxRetries} THEN #{slowRetrySeconds}
                         ELSE LEAST(300, 5 * POW(2, LEAST(retry_count, 6))) END, NOW(3)),
                retry_count = retry_count + 1, last_error = #{error},
                claim_token = NULL, lease_until = NULL
            WHERE event_id = #{id} AND status = 'PROCESSING'
              AND claim_token = #{token} AND lease_until > NOW(3)
            """)
    int retry(@Param("id") String id, @Param("token") String token,
              @Param("error") String error, @Param("maxRetries") int maxRetries,
              @Param("slowRetrySeconds") int slowRetrySeconds);
}
