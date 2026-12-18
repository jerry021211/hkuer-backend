package com.hkuer.hkuer.mapper.userface;

import org.apache.ibatis.annotations.*;
import java.util.*;

public interface MeshContentMapper {
    @Insert("INSERT IGNORE INTO publish_batch(user_id,request_key,payload_hash) VALUES(#{user},#{key},#{hash})") void beginBatch(@Param("user")String user,@Param("key")String key,@Param("hash")String hash);
    @Select("SELECT payload_hash hash,result_json result FROM publish_batch WHERE user_id=#{user} AND request_key=#{key} FOR UPDATE") Map<String,Object> lockBatch(@Param("user")String user,@Param("key")String key);
    @Update("UPDATE publish_batch SET result_json=#{result} WHERE user_id=#{user} AND request_key=#{key}") void finishBatch(@Param("user")String user,@Param("key")String key,@Param("result")String result);

    String BASE = " FROM post p JOIN post_meta m ON m.post_id=p.id ";
    String CONTENT = " LEFT JOIN post_content c ON c.post_id=p.id ";
    String AUTHOR = " LEFT JOIN user u ON u.id=p.author_id ";
    String MARKET = " LEFT JOIN market_item mi ON mi.post_id=p.id ";
    String FILTER = """
        WHERE p.status=1
        <if test="boardId != null">AND p.board_id=#{boardId}</if>
        <if test="kind != null and kind != ''">AND m.kind=#{kind}</if>
        <if test="keyword != null and keyword != ''">
          AND (p.title LIKE CONCAT('%',#{keyword},'%') OR c.content_md LIKE CONCAT('%',#{keyword},'%')
            OR m.company LIKE CONCAT('%',#{keyword},'%') OR m.role LIKE CONCAT('%',#{keyword},'%')
            OR m.region LIKE CONCAT('%',#{keyword},'%')
            <choose>
              <when test="kind == 'market'">
                OR mi.brand LIKE CONCAT('%',#{keyword},'%') OR mi.trade_location LIKE CONCAT('%',#{keyword},'%')
              </when>
              <when test="kind == null or kind == ''">
                OR p.id IN (SELECT post_id FROM market_item WHERE brand LIKE CONCAT('%',#{keyword},'%')
                            OR trade_location LIKE CONCAT('%',#{keyword},'%'))
              </when>
            </choose>)
        </if>
        <if test="tag != null and tag != ''">AND EXISTS (SELECT 1 FROM post_tag pt WHERE pt.post_id=p.id AND pt.tag=#{tag})</if>
        <if test="category != null and category != ''">AND m.category=#{category}</if>
        <if test="region != null and region != ''">
          AND <choose>
            <when test="region == '港岛'">m.region IN ('港岛','薄扶林','坚尼地城','西营盘','石塘咀','上环','中环','金钟','湾仔','铜锣湾','北角','鲗鱼涌','香港仔')</when>
            <when test="region == '九龙'">m.region IN ('九龙','观塘','尖沙咀','旺角','油麻地','红磡','何文田','九龙塘','深水埗')</when>
            <when test="region == '新界'">m.region IN ('新界','荃湾','沙田','大埔','屯门','元朗','将军澳')</when>
            <when test="region == '深圳'">m.region IN ('深圳','深圳南山','深圳福田','深圳罗湖')</when>
            <otherwise>m.region=#{region}</otherwise>
          </choose>
        </if>
        <if test="courseId != null">AND m.course_id=#{courseId}</if>
        <if test="author != null and author != ''">AND p.author_id=#{author} AND m.anonymous=false</if>
        """;
    String COLUMNS="""
        SELECT CAST(p.id AS CHAR) id,p.title,p.content_version contentVersion,c.content_md content,p.status,p.is_top isTop,p.created_at createdAt,p.author_id authorId,
        u.nickname authorName,u.avatar authorAvatar,p.like_num likeCount,p.fav_num favoriteCount,p.view_count viewCount,
        m.kind,m.category,m.anonymous,m.images,m.tags,m.region,m.rating,m.company,m.role,CAST(m.course_id AS CHAR) courseId
        """;
    String MARKET_COLUMNS = """
        mi.price, COALESCE(mi.negotiable,false) negotiable, mi.condition_label conditionLabel,
        mi.trade_location tradeLocation, mi.brand, mi.sale_status saleStatus
        """;
    String RENTAL_COLUMNS = """
        COALESCE(rp.negotiable,false) negotiable, rp.approximate, rp.gender, rp.rental_type rentalType,
        rp.rent, rp.budget_min budgetMin, rp.budget_max budgetMax, rp.move_in moveIn, rp.lease_term leaseTerm,
        rp.room_types roomTypes, rp.habits, rp.listing_status listingStatus
        """;
    String PRICE_ORDER = """
        <choose>
          <when test="sort == 'low'">mi.price IS NULL, mi.price ASC,</when>
          <when test="sort == 'high'">mi.price DESC,</when>
        </choose>
        """;
    String PAGE_ORDER = " p.is_top DESC,p.created_at DESC,p.id DESC LIMIT #{size} OFFSET #{offset}";
    String IDS = "<foreach collection='ids' item='id' open='(' separator=',' close=')'>#{id}</foreach>";

    String FEED_SELECT = COLUMNS
        +"<if test=\"kind == 'market'\">,"+MARKET_COLUMNS+"</if>"
        +"<if test=\"kind == 'rental'\">,"+RENTAL_COLUMNS+"</if>"
        +BASE+CONTENT+AUTHOR
        +"<if test=\"kind == 'market'\">"+MARKET+"</if>"
        +"<if test=\"kind == 'rental'\"> LEFT JOIN rental_post rp ON rp.post_id=p.id </if>"
        +FILTER;

    @Select("<script>"+FEED_SELECT+" ORDER BY <if test=\"kind == 'market'\">"+PRICE_ORDER+"</if>"+PAGE_ORDER+"</script>")
    List<Map<String,Object>> feed(@Param("kind") String kind,@Param("keyword") String keyword,@Param("tag") String tag,
        @Param("category") String category,@Param("author") String author,@Param("region") String region,
        @Param("courseId") Long courseId,@Param("boardId") Long boardId,@Param("sort") String sort,
        @Param("size") int size,@Param("offset") int offset);

    @Select("<script>"+FEED_SELECT+"""
        AND (p.is_top &lt; #{cursorTop}
          OR (p.is_top = #{cursorTop} AND p.created_at &lt; #{cursorCreatedAt})
          OR (p.is_top = #{cursorTop} AND p.created_at = #{cursorCreatedAt} AND p.id &lt; #{cursorId}))
        ORDER BY p.is_top DESC, p.created_at DESC, p.id DESC LIMIT #{limit}
        </script>
        """)
    List<Map<String,Object>> feedCursor(@Param("kind") String kind,@Param("keyword") String keyword,@Param("tag") String tag,
        @Param("category") String category,@Param("author") String author,@Param("region") String region,
        @Param("courseId") Long courseId,@Param("boardId") Long boardId,@Param("cursorTop") int cursorTop,
        @Param("cursorCreatedAt") java.time.LocalDateTime cursorCreatedAt,@Param("cursorId") long cursorId,@Param("limit") int limit);

    @Delete("DELETE FROM post_tag WHERE post_id=#{postId}")
    void deletePostTags(@Param("postId") long postId);

    @Insert("<script>INSERT IGNORE INTO post_tag(tag,post_id) VALUES <foreach collection='tags' item='t' separator=','>(#{t},#{postId})</foreach></script>")
    void insertPostTags(@Param("postId") long postId,@Param("tags") List<String> tags);

    @Select("<script>SELECT COUNT(*) "+BASE
        +"<if test=\"keyword != null and keyword != ''\">"+CONTENT
        +"<if test=\"kind == 'market'\">"+MARKET+"</if></if>"+FILTER+"</script>")
    long count(@Param("kind") String kind,@Param("keyword") String keyword,@Param("tag") String tag,
        @Param("category") String category,@Param("author") String author,@Param("region") String region,
        @Param("courseId") Long courseId,@Param("boardId") Long boardId);

    @Select(COLUMNS+BASE+CONTENT+AUTHOR+" WHERE p.id=#{id} AND (p.status=1 OR p.author_id=#{viewer} OR #{admin}=true)")
    Map<String,Object> detail(@Param("id") long id,@Param("viewer") String viewer,@Param("admin") boolean admin);

    @Select("<script>SELECT p.id "+BASE+CONTENT+MARKET+FILTER+" ORDER BY "+PRICE_ORDER+PAGE_ORDER+"</script>")
    List<Long> priceOrderedIds(@Param("kind") String kind,@Param("keyword") String keyword,@Param("tag") String tag,
        @Param("category") String category,@Param("author") String author,@Param("region") String region,
        @Param("courseId") Long courseId,@Param("boardId") Long boardId,@Param("sort") String sort,
        @Param("size") int size,@Param("offset") int offset);

    @Select("<script>"+COLUMNS+BASE+CONTENT+AUTHOR+" WHERE p.status=1 AND p.id IN "+IDS
        +" ORDER BY FIELD(p.id,<foreach collection='ids' item='id' separator=','>#{id}</foreach>)</script>")
    List<Map<String,Object>> postsByIds(@Param("ids") List<Long> ids);

    @Select("<script>SELECT mi.post_id postId,"+MARKET_COLUMNS+" FROM market_item mi WHERE mi.post_id IN "+IDS+"</script>")
    List<Map<String,Object>> marketItemsByPostIds(@Param("ids") List<Long> ids);

    @Select("<script>SELECT rp.post_id postId,"+RENTAL_COLUMNS+" FROM rental_post rp WHERE rp.post_id IN "+IDS+"</script>")
    List<Map<String,Object>> rentalPostsByPostIds(@Param("ids") List<Long> ids);

    @Select("<script>SELECT post_id postId, COUNT(*) cnt FROM comment_article WHERE status=1 AND post_id IN "+IDS+" GROUP BY post_id</script>")
    List<Map<String,Object>> commentCounts(@Param("ids") List<Long> ids);

    @Select("<script>SELECT question_id postId, COUNT(*) cnt FROM answer WHERE status=1 AND question_id IN "+IDS+" GROUP BY question_id</script>")
    List<Map<String,Object>> answerCounts(@Param("ids") List<Long> ids);

    @Select("<script>SELECT question_id postId, COUNT(*) cnt FROM question_interaction WHERE kind='same' AND question_id IN "+IDS+" GROUP BY question_id</script>")
    List<Map<String,Object>> sameCounts(@Param("ids") List<Long> ids);

    @Select("<script>SELECT question_id postId, kind FROM question_interaction WHERE user_id=#{viewer} AND question_id IN "+IDS+"</script>")
    List<Map<String,Object>> viewerQuestionInteractions(@Param("ids") List<Long> ids,@Param("viewer") String viewer);
    @Insert("INSERT INTO post_meta(post_id,kind,category,anonymous,images,tags,region,rating,company,role,course_id) VALUES(#{id},#{r.kind},#{r.category},#{r.anonymous},#{images},#{tags},#{r.region},#{r.rating},#{r.company},#{r.role},#{r.courseId})")
    void insertMeta(@Param("id") long id,@Param("r") com.hkuer.hkuer.entity.DTO.MeshContentRequest request,@Param("images") String images,@Param("tags") String tags);
    @Update("UPDATE post_meta SET category=#{r.category},anonymous=#{r.anonymous},images=#{images},tags=#{tags},region=#{r.region},rating=#{r.rating},company=#{r.company},role=#{r.role},course_id=#{r.courseId} WHERE post_id=#{id}")
    void updateMeta(@Param("id")long id,@Param("r")com.hkuer.hkuer.entity.DTO.MeshContentRequest request,@Param("images")String images,@Param("tags")String tags);
    @Update("UPDATE market_item SET price=#{r.price},negotiable=#{r.negotiable},brand=#{r.brand},trade_location=#{r.tradeLocation},condition_label=#{r.conditionLabel} WHERE post_id=#{id}")
    void updateMarket(@Param("id")long id,@Param("r")com.hkuer.hkuer.entity.DTO.MeshContentRequest request);
    @Update("UPDATE rental_post SET rental_type=#{r.rentalType},rent=#{r.rent},negotiable=#{r.negotiable},approximate=#{r.approximate},budget_min=#{r.budgetMin},budget_max=#{r.budgetMax},room_types=#{rooms},lease_term=#{r.leaseTerm},move_in=#{r.moveIn},gender=#{r.gender},habits=#{habits} WHERE post_id=#{id}")
    void updateRental(@Param("id")long id,@Param("r")com.hkuer.hkuer.entity.DTO.MeshContentRequest request,@Param("rooms")String rooms,@Param("habits")String habits);
    @Select("SELECT CAST(a.id AS CHAR) id,CAST(a.question_id AS CHAR) questionId,a.author_id authorId,u.nickname authorName,u.avatar authorAvatar,a.content,a.anonymous,a.accepted,a.created_at createdAt,(SELECT COUNT(*) FROM answer_like l WHERE l.answer_id=a.id) likeCount,EXISTS(SELECT 1 FROM answer_like l WHERE l.answer_id=a.id AND l.user_id=#{viewer}) liked FROM answer a LEFT JOIN user u ON u.id=a.author_id WHERE a.question_id=#{id} AND a.status=1 ORDER BY a.accepted DESC,a.created_at,a.id")
    List<Map<String,Object>> answers(@Param("id") long id,@Param("viewer") String viewer);
    @Insert("INSERT INTO answer(id,question_id,author_id,content,anonymous) VALUES(#{id},#{questionId},#{author},#{content},#{anonymous})")
    void answer(@Param("id") long id,@Param("questionId") long questionId,@Param("author") String author,@Param("content") String content,@Param("anonymous") boolean anonymous);
    @Insert("INSERT IGNORE INTO question_interaction(question_id,user_id,kind) VALUES(#{id},#{user},#{kind})")
    void follow(@Param("id") long id,@Param("user") String user,@Param("kind") String kind);
    @Delete("DELETE FROM question_interaction WHERE question_id=#{id} AND user_id=#{user} AND kind=#{kind}")
    void unfollow(@Param("id") long id,@Param("user") String user,@Param("kind") String kind);
    @Select("SELECT CAST(id AS CHAR) id,title,content,pinned,category,created_at createdAt FROM announcement WHERE status=1 ORDER BY pinned DESC,created_at DESC,id DESC")
    List<Map<String,Object>> announcements();
    @Select("SELECT (SELECT COUNT(*) FROM page_feedback WHERE page_key=#{page}) count,EXISTS(SELECT 1 FROM page_feedback WHERE page_key=#{page} AND user_id=#{user}) helpful")
    Map<String,Object> pageFeedback(@Param("page")String page,@Param("user")String user);
    @Insert("INSERT IGNORE INTO page_feedback(page_key,user_id) VALUES(#{page},#{user})")
    void addPageFeedback(@Param("page")String page,@Param("user")String user);
    @Delete("DELETE FROM page_feedback WHERE page_key=#{page} AND user_id=#{user}")
    void removePageFeedback(@Param("page")String page,@Param("user")String user);
    @Select("SELECT COUNT(*) FROM answer a JOIN post p ON p.id=a.question_id WHERE p.status=1 AND a.status=1") long answerCount();
    @Select("SELECT CAST(id AS CHAR) id,author_id authorId,CAST(question_id AS CHAR) questionId,status FROM answer WHERE id=#{id}") Map<String,Object> answerById(long id);
    @Insert("INSERT IGNORE INTO answer_like(answer_id,user_id) VALUES(#{id},#{user})") void likeAnswer(@Param("id") long id,@Param("user") String user);
    @Delete("DELETE FROM answer_like WHERE answer_id=#{id} AND user_id=#{user}") void unlikeAnswer(@Param("id") long id,@Param("user") String user);
    @Update("UPDATE answer SET status=2 WHERE id=#{id}") void deleteAnswer(long id);
    @Select("SELECT id,author_id authorId,status FROM post WHERE id=#{id} FOR UPDATE") Map<String,Object> lockPost(long id);
    @Select("SELECT author_id authorId,question_id questionId,status FROM answer WHERE id=#{id} FOR UPDATE") Map<String,Object> lockAnswer(long id);
    @Update("UPDATE answer SET content=#{content},anonymous=#{anonymous} WHERE id=#{id}") void updateAnswer(@Param("id")long id,@Param("content")String content,@Param("anonymous")boolean anonymous);
    @Update("UPDATE answer SET accepted=(id=#{answerId} AND status=1) WHERE question_id=#{id}") void acceptAnswer(@Param("id") long id,@Param("answerId") long answerId);
    @Update("UPDATE answer SET accepted=false WHERE question_id=#{id} AND id=#{answerId}") void unacceptAnswer(@Param("id") long id,@Param("answerId") long answerId);
    @Delete("DELETE FROM post_meta WHERE post_id=#{postId}") void deletePostMeta(long postId);
    @Delete("DELETE FROM market_item WHERE post_id=#{postId}") void deleteMarketItem(long postId);
    @Delete("DELETE FROM rental_post WHERE post_id=#{postId}") void deleteRentalPost(long postId);
    @Delete("DELETE FROM question_interaction WHERE question_id=#{postId}") void deleteQuestionInteractions(long postId);
    @Delete("DELETE al FROM answer_like al JOIN answer a ON a.id=al.answer_id WHERE a.question_id=#{postId}") void deleteAnswerLikesByQuestion(long postId);
    @Delete("DELETE FROM answer WHERE question_id=#{postId}") void deleteAnswersByQuestion(long postId);
    @Insert("INSERT INTO notification(id,user_id,actor_id,kind,title,content,target_path) VALUES(#{id},#{recipient},#{actor},#{kind},#{title},#{content},#{path})")
    void notify(@Param("id") long id,@Param("recipient") String recipient,@Param("actor") String actor,@Param("kind") String kind,@Param("title") String title,@Param("content") String content,@Param("path") String path);
    @Insert("INSERT INTO market_item(post_id,price,negotiable,brand,trade_location,condition_label) VALUES(#{id},#{r.price},#{r.negotiable},#{r.brand},#{r.tradeLocation},#{r.conditionLabel})")
    void market(@Param("id")long id,@Param("r")com.hkuer.hkuer.entity.DTO.MeshContentRequest request);
    @Insert("INSERT INTO rental_post(post_id,rental_type,rent,negotiable,approximate,budget_min,budget_max,room_types,lease_term,move_in,gender,habits) VALUES(#{id},#{r.rentalType},#{r.rent},#{r.negotiable},#{r.approximate},#{r.budgetMin},#{r.budgetMax},#{rooms},#{r.leaseTerm},#{r.moveIn},#{r.gender},#{habits})")
    void rental(@Param("id")long id,@Param("r")com.hkuer.hkuer.entity.DTO.MeshContentRequest request,@Param("rooms")String rooms,@Param("habits")String habits);
    @Update("UPDATE market_item SET sale_status=#{status} WHERE post_id=#{id}") void marketStatus(@Param("id")long id,@Param("status")String status);
    @Update("UPDATE rental_post SET listing_status=#{status} WHERE post_id=#{id}") void rentalStatus(@Param("id")long id,@Param("status")String status);
    @Select("SELECT COUNT(*) FROM post_meta WHERE post_id=#{id} AND anonymous=true") int anonymous(long id);
}
