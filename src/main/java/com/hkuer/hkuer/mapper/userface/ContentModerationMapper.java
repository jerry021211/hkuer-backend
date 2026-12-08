package com.hkuer.hkuer.mapper.userface;

import com.hkuer.hkuer.entity.PO.ContentModerationTask;
import org.apache.ibatis.annotations.*;
import java.util.List;
import java.util.Map;

@Mapper
public interface ContentModerationMapper {
    @Select("SELECT kind FROM post_meta WHERE post_id=#{id}")
    String kind(long id);
    @Select("SELECT content_md FROM post_content WHERE post_id=#{id}")
    String content(long id);
    @Insert("""
        INSERT INTO content_moderation_task(task_id,post_id,content_version,text_snapshot,status,reason)
        VALUES(#{taskId},#{postId},#{contentVersion},#{textSnapshot},#{status},#{reason})
        """)
    void insert(ContentModerationTask task);

    @Select("SELECT * FROM content_moderation_task WHERE task_id=#{id}")
    ContentModerationTask find(String id);

    @Select("SELECT * FROM content_moderation_task WHERE task_id=#{id} FOR UPDATE")
    ContentModerationTask lock(String id);

    @Select("SELECT * FROM content_moderation_task WHERE post_id=#{id} AND content_version=#{version}")
    ContentModerationTask current(@Param("id") long id,@Param("version") long version);

    @Update("""
        UPDATE content_moderation_task SET status='SUPERSEDED',claim_token=NULL,lease_until=NULL,updated_at=NOW(3)
        WHERE post_id=#{id} AND status IN ('QUEUED','PROCESSING','RETRY_WAIT','NEEDS_ATTENTION')
        """)
    void supersede(long id);

    @Update("""
        UPDATE content_moderation_task SET status='PROCESSING',attempts=attempts+1,
        claim_token=#{token},lease_until=TIMESTAMPADD(SECOND,#{lease},NOW(3)),updated_at=NOW(3)
        WHERE task_id=#{id} AND status='QUEUED'
        """)
    int claim(@Param("id") String id,@Param("token") String token,@Param("lease") int lease);

    @Update("""
        UPDATE content_moderation_task SET lease_until=TIMESTAMPADD(SECOND,#{lease},NOW(3))
        WHERE task_id=#{id} AND status='PROCESSING' AND claim_token=#{token} AND lease_until>NOW(3)
        """)
    int renew(@Param("id") String id,@Param("token") String token,@Param("lease") int lease);

    @Update("""
        UPDATE content_moderation_task SET status=#{status},reason=#{reason},last_error=#{error},request_id=#{requestId},
        next_retry_at=TIMESTAMPADD(SECOND,#{delay},NOW(3)),claim_token=NULL,lease_until=NULL,updated_at=NOW(3)
        WHERE task_id=#{id} AND status='PROCESSING' AND claim_token=#{token} AND lease_until>NOW(3)
        """)
    int finish(@Param("id") String id,@Param("token") String token,@Param("status") String status,
               @Param("reason") String reason,@Param("error") String error,@Param("requestId") String requestId,
               @Param("delay") int delay);

    @Select("""
        SELECT * FROM content_moderation_task
        WHERE (status='RETRY_WAIT' AND next_retry_at<=NOW(3))
           OR (status='PROCESSING' AND lease_until<=NOW(3))
           OR (status='QUEUED' AND updated_at<TIMESTAMPADD(SECOND,-120,NOW(3))
               AND NOT EXISTS (SELECT 1 FROM outbox_event e
                   WHERE e.aggregate_id=CAST(content_moderation_task.post_id AS CHAR)
                   AND e.event_type='POST_MODERATION_REQUESTED' AND e.status!='PUBLISHED'))
        ORDER BY updated_at LIMIT 25
        """)
    List<ContentModerationTask> recoverable();

    @Update("""
        UPDATE content_moderation_task SET status='QUEUED',claim_token=NULL,lease_until=NULL,updated_at=NOW(3)
        WHERE task_id=#{id} AND ((status='RETRY_WAIT' AND next_retry_at<=NOW(3))
          OR (status='PROCESSING' AND lease_until<=NOW(3))
          OR (status='QUEUED' AND updated_at<TIMESTAMPADD(SECOND,-120,NOW(3))))
        """)
    int requeue(String id);

    @Update("""
        UPDATE content_moderation_task SET status='NEEDS_ATTENTION',reason='审核服务暂未完成，请等待人工处理',
        claim_token=NULL,lease_until=NULL,updated_at=NOW(3) WHERE task_id=#{id}
        """)
    void exhausted(String id);

    @Update("""
        UPDATE content_moderation_task SET status='QUEUED',attempts=0,reason=NULL,last_error=NULL,
        claim_token=NULL,lease_until=NULL,updated_at=NOW(3) WHERE task_id=#{id} AND status='NEEDS_ATTENTION'
        """)
    int retryManually(String id);

    @Update("""
        UPDATE content_moderation_task SET status=#{status},reason=#{reason},last_error=NULL,claim_token=NULL,lease_until=NULL,
        updated_at=NOW(3) WHERE post_id=#{id} AND content_version=#{version}
        """)
    void decide(@Param("id") long id,@Param("version") long version,@Param("status") String status,@Param("reason") String reason);

    @Select("""
        SELECT COUNT(*) FROM post_appeal WHERE post_id=#{id} AND status=0
        """)
    int pendingAppeals(long id);

    @Insert("INSERT IGNORE INTO post_submission(user_id,scope,request_key,payload_hash) VALUES(#{user},#{scope},#{key},#{hash})")
    void beginSubmission(@Param("user") String user,@Param("scope") String scope,@Param("key") String key,@Param("hash") String hash);
    @Select("SELECT * FROM post_submission WHERE user_id=#{user} AND scope=#{scope} AND request_key=#{key} FOR UPDATE")
    Map<String,Object> lockSubmission(@Param("user") String user,@Param("scope") String scope,@Param("key") String key);
    @Update("UPDATE post_submission SET post_id=#{id},result_code=#{code} WHERE user_id=#{user} AND scope=#{scope} AND request_key=#{key}")
    void finishSubmission(@Param("user") String user,@Param("scope") String scope,@Param("key") String key,@Param("id") long id,@Param("code") String code);
}
