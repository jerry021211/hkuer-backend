package com.hkuer.hkuer.service.impl.userface;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.hkuer.hkuer.entity.PO.Board;
import java.util.concurrent.ConcurrentHashMap;
import com.hkuer.hkuer.common.Result;
import com.hkuer.hkuer.entity.DTO.*;
import com.hkuer.hkuer.entity.VO.MeshPage;
import com.hkuer.hkuer.entity.PO.User;
import com.hkuer.hkuer.mapper.userface.*;
import com.hkuer.hkuer.messaging.InteractionCacheService;
import com.hkuer.hkuer.service.userface.*;
import com.hkuer.hkuer.exception.BusinessException;
import com.hkuer.hkuer.utils.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.jsoup.Jsoup;
import org.jsoup.safety.Safelist;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.DateTimeException;
import java.time.LocalDateTime;
import java.util.*;

@Service @RequiredArgsConstructor
public class MeshContentServiceImpl implements MeshContentService {
    private final com.hkuer.hkuer.moderation.PostSubmissionService submissions;
    private final MeshContentMapper mapper;
    private final UserMapper userMapper;
    private final PostService postService;
    private final MuteService muteService;
    private final SnowflakeIdGenerator ids;
    private final ObjectMapper json;
    private final ViewCountService views;
    private final AttachmentMapper attachments;
    private final OssService storage;
    private final MeshCourseMapper courseMapper;
    private final InteractionCacheService interactionCache;
    private final BoardMapper boards;
    private final MeshFeedCacheService feedCache;
    @Autowired(required=false) private MeshUnreadCacheService unreadCache;
    private final Map<String,Long> boardIds = new ConcurrentHashMap<>();

    private Long boardId(String kind) {
        if (kind == null || kind.isEmpty()) return null;
        return boardIds.computeIfAbsent(kind, slug -> {
            Board board = boards.selectOne(new QueryWrapper<Board>().eq("slug", slug));
            return board == null ? null : board.getId();
        });
    }
    private void checkPage(String page){if(!"app-guide".equals(page))throw new BusinessException("404","页面不存在");}
    public Map<String,Object> pageFeedback(String page){checkPage(page);var result=mapper.pageFeedback(page,UserContext.getCurrentUserId());result.put("helpful",((Number)result.get("helpful")).intValue()>0);return result;}
    @Transactional public void pageFeedback(String page,boolean helpful){checkPage(page);String user=actor();if(helpful)mapper.addPageFeedback(page,user);else mapper.removePageFeedback(page,user);}

    record Cursor(int isTop, LocalDateTime createdAt, long id) {}

    static String encodeCursor(Map<String,Object> row) {
        LocalDateTime created = switch (row.get("createdAt")) {
            case LocalDateTime time -> time;
            case Timestamp timestamp -> timestamp.toLocalDateTime();
            default -> LocalDateTime.parse(row.get("createdAt").toString());
        };
        String raw = row.get("isTop") + "|" + created + "|" + postId(row);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(raw.getBytes(StandardCharsets.UTF_8));
    }

    static Cursor decodeCursor(String cursor) {
        try {
            String raw = new String(Base64.getUrlDecoder().decode(cursor),StandardCharsets.UTF_8);
            String[] fields = raw.split("\\|",-1);
            if (fields.length != 3) throw new IllegalArgumentException();
            int top = Integer.parseInt(fields[0]);
            long id = Long.parseLong(fields[2]);
            if ((top != 0 && top != 1) || id <= 0) throw new IllegalArgumentException();
            return new Cursor(top,LocalDateTime.parse(fields[1]),id);
        } catch (IllegalArgumentException | DateTimeException e) {
            throw new BusinessException("400","无效的分页游标");
        }
    }

    public MeshPage<Map<String,Object>> feed(String kind,String keyword,String tag,String category,String author,
            String region,Long courseId,String sort,int current,int size,String cursor) {
        int pageNo = Math.max(1,Math.min(current,10000));
        int limit = Math.max(1,Math.min(size,50));
        MeshPage<Map<String,Object>> page;
        if (cursor != null && !cursor.isBlank()) {
            if (!"latest".equals(sort)) throw new BusinessException("400","游标分页仅支持默认排序");
            Cursor after = decodeCursor(cursor);
            var rows = mapper.feedCursor(kind,keyword,tag,category,author,region,courseId,boardId(kind),
                    after.isTop(),after.createdAt(),after.id(),limit+1);
            boolean more = rows.size() > limit;
            if (more) rows = rows.subList(0,limit);
            hydrate(rows,kind == null || kind.isEmpty());
            page = new MeshPage<>(rows,-1L,1,limit,0L,more ? encodeCursor(rows.getLast()) : null,more);
        } else if (MeshFeedCacheService.eligible(kind,keyword,tag,category,author,region,courseId,sort,pageNo,limit)) {
            page = feedCache.getOrLoadFeed(kind,pageNo,() -> loadFeed(kind,"","","","","",null,sort,pageNo,limit));
        } else {
            page = loadFeed(kind,keyword,tag,category,author,region,courseId,sort,pageNo,limit);
        }
        fillPostStates(page.records());
        page.records().forEach(this::prepare);
        return page;
    }

    private MeshPage<Map<String,Object>> loadFeed(String kind,String keyword,String tag,String category,
            String author,String region,Long courseId,String sort,int current,int size) {
        Long board = boardId(kind);
        int offset = (current-1)*size;
        boolean global = kind == null || kind.isEmpty();
        List<Map<String,Object>> rows;
        if (global && ("low".equals(sort) || "high".equals(sort))) {
            var ordered = mapper.priceOrderedIds(kind,keyword,tag,category,author,region,courseId,board,sort,size,offset);
            rows = ordered.isEmpty() ? List.of() : mapper.postsByIds(ordered);
        } else {
            rows = mapper.feed(kind,keyword,tag,category,author,region,courseId,board,sort,size,offset);
        }
        hydrate(rows,global);
        long total = mapper.count(kind,keyword,tag,category,author,region,courseId,board);
        if ("latest".equals(sort)) {
            boolean more = (long)current * size < total;
            String next = more && !rows.isEmpty() ? encodeCursor(rows.getLast()) : null;
            return new MeshPage<>(rows,total,current,size,(total+size-1)/size,next,more);
        }
        return new MeshPage<>(rows,total,current,size);
    }

    private Map<String,Object> loadPublishedDetail(long id) {
        var row = mapper.detail(id,null,false);
        if (row == null || !(row.get("status") instanceof Number status) || status.intValue() != 1) return null;
        hydrate(List.of(row),true);
        return row;
    }

    public Map<String,Object> detail(long id) {
        var row = feedCache.getOrLoadDetail(id, () -> loadPublishedDetail(id));
        if (row == null) {
            if (UserContext.getCurrentUserId() == null) throw new BusinessException("404","内容不存在或暂不可见");
            row = visible(id);
            hydrate(List.of(row),true);
        }
        fillPostStates(List.of(row));
        if (((Number)row.get("status")).intValue() == 1) views.incrementViewCountAsync(id,UserContext.getCurrentUserId());
        prepare(row);
        return row;
    }

    private static long postId(Map<String,Object> row) {
        return Long.parseLong(row.get("id").toString());
    }

    private static List<Long> idsOf(List<Map<String,Object>> rows, String kind) {
        return rows.stream().filter(row -> kind.equals(row.get("kind"))).map(MeshContentServiceImpl::postId).toList();
    }

    private static void merge(Map<Long,Map<String,Object>> index, List<Map<String,Object>> values, String count) {
        for (var value : values) {
            var row = index.get(((Number)value.get("postId")).longValue());
            if (count != null) row.put(count, ((Number)value.get("cnt")).longValue());
            else value.forEach((key,v) -> { if (!"postId".equals(key)) row.put(key,v); });
        }
    }

    private void hydrate(List<Map<String,Object>> rows, boolean extensions) {
        for (int first=0; first<rows.size(); first+=20) {
            var batch = rows.subList(first, Math.min(first+20,rows.size()));
            Map<Long,Map<String,Object>> index = new LinkedHashMap<>();
            for (var row : batch) {
                index.put(postId(row),row);
                row.put("commentCount",0L);
                row.put("answerCount",0L);
                row.put("sameCount",0L);
            }
            if (extensions) {
                var market = idsOf(batch,"market");
                var rental = idsOf(batch,"rental");
                if (!market.isEmpty()) merge(index,mapper.marketItemsByPostIds(market),null);
                if (!rental.isEmpty()) merge(index,mapper.rentalPostsByPostIds(rental),null);
            }
            for (var row : batch) row.put("negotiable",truth(row.get("negotiable")));
            merge(index,mapper.commentCounts(List.copyOf(index.keySet())),"commentCount");
            var questions = idsOf(batch,"qa");
            if (!questions.isEmpty()) {
                merge(index,mapper.answerCounts(questions),"answerCount");
                merge(index,mapper.sameCounts(questions),"sameCount");
            }
        }
    }
    private Map<String,Object> visible(long id) {
        var row=mapper.detail(id,UserContext.getCurrentUserId(),isAdmin());
        if(row==null) throw new BusinessException("404","内容不存在或暂不可见");
        return row;
    }
    private boolean isAdmin(){String id=UserContext.getCurrentUserId(); User u=id==null?null:userMapper.selectById(id);return u!=null && Integer.valueOf(1).equals(u.getUsertype());}
    private void fillPostStates(List<Map<String,Object>> rows) {
        if (rows.isEmpty()) return;
        String viewer = UserContext.getCurrentUserId();
        var states = interactionCache.postStates(viewer,rows.stream().map(MeshContentServiceImpl::postId).toList());
        Map<Long,Map<String,Object>> questions = new LinkedHashMap<>();
        for (var row : rows) {
            long id = postId(row);
            var state = states.get(id);
            row.put("liked",state.liked());
            row.put("favorited",state.favorited());
            row.put("same",false);
            row.put("watching",false);
            row.put("disliked",false);
            if (viewer != null && "qa".equals(row.get("kind"))) questions.put(id,row);
        }
        var ids = List.copyOf(questions.keySet());
        for (int first=0; first<ids.size(); first+=20) {
            var batch = ids.subList(first,Math.min(first+20,ids.size()));
            for (var entry : mapper.viewerQuestionInteractions(batch,viewer)) {
                var row = questions.get(((Number)entry.get("postId")).longValue());
                switch (entry.get("kind").toString()) {
                    case "same" -> row.put("same",true);
                    case "watch" -> row.put("watching",true);
                    case "dislike" -> row.put("disliked",true);
                }
            }
        }
    }
    public String actor(){String user=UserContext.getCurrentUserId();if(user==null)throw new BusinessException("401","请先登录");if(muteService.isMuted(user))throw new BusinessException("403","禁言期间暂不能发布内容");return user;}
    private void prepare(Map<String,Object> row) {
        for(String field:List.of("images","tags","roomTypes","habits")) {
            try {row.put(field,json.readValue(Objects.toString(row.get(field),"[]"),List.class));}
            catch(Exception e){row.put(field,List.of());}
        }
        boolean anonymous=truth(row.get("anonymous"));
        row.put("own",Objects.equals(row.get("authorId"),UserContext.getCurrentUserId()));
        if(anonymous) {row.put("authorName","匿名用户");row.remove("authorAvatar");row.remove("authorId");}
        if(UserContext.getCurrentUserId()==null && "qa".equals(row.get("kind"))) {
            row.put("locked",true);row.put("content","");row.put("images",List.of());row.put("authorName","登录后查看");row.remove("authorAvatar");row.remove("authorId");
        }
    }
    private boolean truth(Object value){return Boolean.TRUE.equals(value) || (value instanceof Number n && n.intValue()!=0);}
    private void validate(MeshContentRequest r) {
        if(r==null||r.getKind()==null||!Set.of("qa","job","life","market","rental").contains(r.getKind()))throw new BusinessException("400","不支持的内容类型");
        if(r.getTitle()==null || r.getTitle().isBlank() || r.getTitle().length()>("qa".equals(r.getKind())?200:100))throw new BusinessException("400","请填写符合长度限制的标题");
        if(r.getContent()!=null && r.getContent().length()>5000)throw new BusinessException("400","正文不能超过 5000 字");
        if(Set.of("job","life","rental").contains(r.getKind())&&(r.getContent()==null||r.getContent().isBlank()))throw new BusinessException("400","请填写正文");
        if(r.getRoomTypes()==null)r.setRoomTypes(List.of());if(r.getHabits()==null)r.setHabits(List.of());
        if(r.getRoomTypes().size()>10||r.getHabits().size()>10||java.util.stream.Stream.concat(r.getRoomTypes().stream(),r.getHabits().stream()).anyMatch(v->v==null||v.isBlank()||v.length()>32))throw new BusinessException("400","房型或生活习惯格式不正确");
        checkLength(r.getRegion(),64);checkLength(r.getCategory(),32);checkLength(r.getCompany(),100);checkLength(r.getRole(),100);checkLength(r.getBrand(),64);checkLength(r.getTradeLocation(),100);checkLength(r.getConditionLabel(),32);checkLength(r.getLeaseTerm(),32);checkLength(r.getGender(),32);
        if(r.getImages()==null)r.setImages(List.of());
        r.setTags(r.getTags()==null ? List.of() : r.getTags().stream().filter(Objects::nonNull)
                .map(String::trim).filter(t -> !t.isBlank()).distinct().toList());
        if(r.getTags().size()>("life".equals(r.getKind())?10:5) || r.getTags().stream().anyMatch(t -> t.length()>30))throw new BusinessException("400","标签数量或长度不符合要求");
        if("qa".equals(r.getKind()) && r.getTags().isEmpty())throw new BusinessException("400","请选择至少一个标签");
        if(r.getImages().size()>("qa".equals(r.getKind())?2:9) || ("life".equals(r.getKind()) && r.getImages().isEmpty()))throw new BusinessException("400","图片数量不符合要求");
        for(String image:r.getImages())if(image==null || !image.matches("(/java/media/[a-f0-9-]+\\.(jpg|png|gif)|https://[^\\s<>\"']+)"))throw new BusinessException("400","图片地址不正确");
        if(r.getRating()!=null && (r.getRating()<1 || r.getRating()>5))throw new BusinessException("400","评分范围为 1 至 5");
        for(String image:r.getImages())if(storage.isManagedUrl(image)&&attachments.owned(image,UserContext.getCurrentUserId())==0)throw new BusinessException("403","请使用自己上传的图片");
        if(r.getCourseId()!=null&&courseMapper.detail(r.getCourseId(),UserContext.getCurrentUserId())==null)throw new BusinessException("404","关联课程不存在");
        if("market".equals(r.getKind())) {
            if(r.getImages().isEmpty())throw new BusinessException("400","请上传商品图片");
            if(!r.isNegotiable() && r.getPrice()==null)throw new BusinessException("400","请填写价格或选择面议");
            money(r.getPrice());r.setAnonymous(false);
        }
        if("rental".equals(r.getKind())) {
            if(!Set.of("listing","roommate","wanted").contains(Objects.toString(r.getRentalType(),"")))throw new BusinessException("400","请选择租房类型");
            if("listing".equals(r.getRentalType()) && (r.getRegion()==null || r.getRegion().isBlank() || r.getImages().isEmpty() || r.getImages().size()>3 || (!r.isNegotiable()&&r.getRent()==null)))throw new BusinessException("400","请填写地区、租金及 1–3 张图片");
            money(r.getRent());money(r.getBudgetMin());money(r.getBudgetMax());
            if(r.getBudgetMin()!=null&&r.getBudgetMax()!=null&&r.getBudgetMin().compareTo(r.getBudgetMax())>0)throw new BusinessException("400","最低预算不能高于最高预算");
            r.setCategory(r.getRentalType());r.setAnonymous(false);
        }
    }
    private PostInsertRequest postRequest(MeshContentRequest r) {
        var post=new PostInsertRequest();post.setTitle(r.getTitle().trim());
        // Use the existing sanitizer, moderation, attachment activation and payment/appeal status.
        post.setContent(Objects.toString(r.getContent(),"")+r.getImages().stream().map(url -> "<img src=\""+url+"\" />").reduce("",String::concat));
        post.setContentVersion(r.getContentVersion());
        post.setBoardName(Map.of("qa","问答","job","求职","life","生活","market","二手","rental","租房").get(r.getKind()));
        return post;
    }
    @Transactional public Result create(MeshContentRequest r) {
        actor();validate(r);
        Result replay=submissions.replay("MESH",r.getRequestKey(),r);
        if(replay!=null){replay.setData(replay.getData().toString());return replay;}
        Result result=postService.insertPost(postRequest(r));
        if(!Set.of("200","3000","3001").contains(result.getCode())) return result;
        long id=((Number)result.getData()).longValue();
        try {mapper.insertMeta(id,r,json.writeValueAsString(r.getImages()),json.writeValueAsString(r.getTags()));
            if (!r.getTags().isEmpty()) mapper.insertPostTags(id,r.getTags());
            if("market".equals(r.getKind()))mapper.market(id,r);
            if("rental".equals(r.getKind()))mapper.rental(id,r,json.writeValueAsString(r.getRoomTypes()),json.writeValueAsString(r.getHabits()));
        }
        catch(com.fasterxml.jackson.core.JsonProcessingException e){throw new IllegalStateException(e);}
        submissions.complete("MESH",r.getRequestKey(),result);
        feedCache.evictKind(r.getKind());
        result.setData(Long.toString(id));return result;
    }
    public Map<String,Object> editable(long id) {
        String user=actor();var row=visible(id);
        if(!user.equals(row.get("authorId")))throw new BusinessException("403","只能编辑自己发布的内容");
        int status=((Number)row.get("status")).intValue();
        if(!Set.of(1,3,4,5).contains(status))throw new BusinessException("403","已下架的内容不能编辑");
        hydrate(List.of(row),true);
        var body=Jsoup.parseBodyFragment(Objects.toString(row.get("content"),""));
        body.outputSettings().prettyPrint(false);body.select("img").remove();
        row.put("content",body.body().html());fillPostStates(List.of(row));prepare(row);return row;
    }
    @Transactional public Result update(long id,MeshContentRequest r) {
        actor();
        if(r==null)throw new BusinessException("400","内容不能为空");
        Result replay=submissions.replay("EDIT",r.getRequestKey(),java.util.Map.of("id",id,"request",r));
        if(replay!=null){replay.setData(replay.getData().toString());return replay;}
        var original=editable(id);
        if(r==null||!Objects.equals(original.get("kind"),r.getKind()))throw new BusinessException("400","编辑不能更改内容板块");
        validate(r);Result result=postService.updatePost(id,postRequest(r));
        if(!Set.of("200","3000","3001").contains(result.getCode()))return result;
        try {
            mapper.updateMeta(id,r,json.writeValueAsString(r.getImages()),json.writeValueAsString(r.getTags()));
            mapper.deletePostTags(id);
            if (!r.getTags().isEmpty()) mapper.insertPostTags(id,r.getTags());
            if("market".equals(r.getKind()))mapper.updateMarket(id,r);
            if("rental".equals(r.getKind()))mapper.updateRental(id,r,json.writeValueAsString(r.getRoomTypes()),json.writeValueAsString(r.getHabits()));
        } catch(com.fasterxml.jackson.core.JsonProcessingException e){throw new IllegalStateException(e);}
        submissions.complete("EDIT",r.getRequestKey(),result);
        feedCache.evictPost(id,r.getKind());
        result.setData(Long.toString(id));return result;
    }
    public List<Map<String,Object>> answers(long id) {
        visible(id);if(UserContext.getCurrentUserId()==null)return List.of();
        var rows=mapper.answers(id,UserContext.getCurrentUserId());rows.forEach(this::prepare);return rows;
    }
    @Transactional public String answer(long id,String content,boolean anonymous) {
        String user=actor();var question=visible(id);
        if(!"qa".equals(question.get("kind")) || ((Number)question.get("status")).intValue()!=1)throw new BusinessException("400","仅可回答已发布的问题");
        if(content==null || content.isBlank() || content.length()>10000)throw new BusinessException("400","回答需为 1–10000 字");
        String safe=Jsoup.clean(content,Safelist.basic());if(Jsoup.parse(safe).text().isBlank())throw new BusinessException("400","回答不能为空");
        long answerId=ids.nextId();mapper.answer(answerId,id,user,safe,anonymous);
        String authorId = question.get("authorId").toString();
        if (!user.equals(authorId)) {
            String text = Jsoup.parse(safe).text();
            mapper.notify(ids.nextId(),authorId,anonymous?null:user,"answer","你的问题有了新回答",
                    text.substring(0,Math.min(200,text.length())),"/question/"+id);
            if (unreadCache != null) unreadCache.evict(authorId);
        }
        feedCache.evictPost(id,"qa");
        return Long.toString(answerId);
    }
    @Transactional public void updateAnswer(long id,String content,boolean anonymous){
        String user=actor();var answer=mapper.lockAnswer(id);
        if(answer==null||((Number)answer.get("status")).intValue()!=1)throw new BusinessException("404","回答不存在");
        if(!user.equals(answer.get("authorId")))throw new BusinessException("403","只能编辑自己的回答");
        long questionId = ((Number)answer.get("questionId")).longValue();
        var question=visible(questionId);
        if(((Number)question.get("status")).intValue()!=1)throw new BusinessException("403","问题暂不可编辑回答");
        if(content==null||content.isBlank()||content.length()>10000)throw new BusinessException("400","回答需为 1–10000 字");
        String safe=Jsoup.clean(content,Safelist.basic());
        if(Jsoup.parse(safe).text().isBlank())throw new BusinessException("400","回答不能为空");
        mapper.updateAnswer(id,safe,anonymous);
        feedCache.evictPost(questionId,"qa");
    }
    @Transactional public void interact(long id,String kind,boolean enabled){String user=actor();var q=visible(id);if(!"qa".equals(q.get("kind")) || !Set.of("same","watch","dislike").contains(kind))throw new BusinessException("400","互动类型无效");if(enabled)mapper.follow(id,user,kind);else mapper.unfollow(id,user,kind);
        if ("same".equals(kind)) feedCache.evictPost(id,"qa");
    }
    @Transactional public void answerAction(long id,String kind,boolean enabled){
        String user=actor();var answer=mapper.answerById(id);if(answer==null || ((Number)answer.get("status")).intValue()!=1)throw new BusinessException("404","回答不存在");
        long questionId=Long.parseLong(answer.get("questionId").toString());var q=visible(questionId);
        switch(kind){
            case "like" -> {if(enabled)mapper.likeAnswer(id,user);else mapper.unlikeAnswer(id,user);}
            case "delete" -> {if(!user.equals(answer.get("authorId")) && !isAdmin())throw new BusinessException("403","无权删除");mapper.deleteAnswer(id);feedCache.evictPost(questionId,"qa");}
            case "accept" -> {
                var lockedPost = mapper.lockPost(questionId);
                if (lockedPost == null || ((Number) lockedPost.get("status")).intValue() != 1)
                    throw new BusinessException("404", "问题不存在或暂不可见");
                if (!user.equals(lockedPost.get("authorId")))
                    throw new BusinessException("403", "仅提问者可以采纳回答");
                if (enabled) mapper.acceptAnswer(questionId, id);
                else mapper.unacceptAnswer(questionId, id);
                feedCache.evictDetail(questionId);
            }
            default -> throw new BusinessException("400","无效操作");
        }
    }
    public Map<String,Object> home() {
        return feedCache.getOrLoadHome(() -> Map.of("announcements",mapper.announcements(),
                "questionCount",mapper.count("qa",null,null,null,null,null,null,boardId("qa")),
                "answerCount",mapper.answerCount()));
    }
    public List<Map<String,Object>> matches(long id){
        var listing=visible(id);if(!"rental".equals(listing.get("kind")))throw new BusinessException("400","仅支持租房匹配");
        hydrate(List.of(listing),true);
        prepare(listing);
        if(!"active".equals(listing.get("listingStatus")))return List.of();
        boolean sourceIsListing="listing".equals(listing.get("rentalType"));
        List<Map<String,Object>> candidates=new ArrayList<>();
        for(String targetType:sourceIsListing?List.of("roommate","wanted"):List.of("listing"))
            candidates.addAll(mapper.feed("rental","","",targetType,"","",null,boardId("rental"),"latest",50,0));
        List<Map<String,Object>> result=new ArrayList<>();
        for(var candidate:candidates){if(candidate.get("id").equals(listing.get("id"))||Objects.equals(candidate.get("authorId"),listing.get("authorId"))||!"active".equals(candidate.get("listingStatus")))continue;prepare(candidate);int possible=0,score=0;List<String> reasons=new ArrayList<>();
            String region=Objects.toString(listing.get("region"),"");if(!region.isBlank()&&!Objects.toString(candidate.get("region"),"").isBlank()){possible+=30;if(region.equals(candidate.get("region"))){score+=30;reasons.add("意向地区一致");}}
            var home=sourceIsListing?listing:candidate;var seeker=sourceIsListing?candidate:listing;
            if(home.get("rent") instanceof Number rent&&(seeker.get("budgetMin") instanceof Number||seeker.get("budgetMax") instanceof Number)){possible+=40;double min=seeker.get("budgetMin") instanceof Number n?n.doubleValue():0,max=seeker.get("budgetMax") instanceof Number n?n.doubleValue():Double.MAX_VALUE;if(rent.doubleValue()>=min&&rent.doubleValue()<=max){score+=40;reasons.add("月租符合预算");}}
            List<?> habits=(List<?>)listing.get("habits"),other=(List<?>)candidate.get("habits");if(!habits.isEmpty()&&!other.isEmpty()){possible+=30;long common=habits.stream().filter(other::contains).count();score+=(int)(30*common/Math.max(habits.size(),other.size()));if(common>0)reasons.add("有 "+common+" 项共同生活习惯");}
            candidate.put("matchScore",possible==0?null:Math.round(score*100f/possible));candidate.put("matchReasons",reasons);result.add(candidate);
        }
        result.sort(Comparator.comparingInt((Map<String,Object> row)->row.get("matchScore") instanceof Number n?n.intValue():-1).reversed());
        var matches=result.stream().limit(6).toList();hydrate(matches,false);fillPostStates(matches);return matches;
    }
    private void checkLength(String value,int max){if(value!=null&&value.length()>max)throw new BusinessException("400","字段长度超过限制 "+max);}
    private void money(java.math.BigDecimal amount){if(amount!=null&&(amount.signum()<0||amount.compareTo(new java.math.BigDecimal("99999999.99"))>0||amount.scale()>2))throw new BusinessException("400","金额不符合要求");}
    @Transactional public void status(long id,String status){String user=actor();var item=visible(id);if(!user.equals(item.get("authorId"))&&!isAdmin())throw new BusinessException("403","仅发布者可以修改状态");String kind=item.get("kind").toString();if(kind.equals("market")&&Set.of("selling","reserved","sold").contains(status))mapper.marketStatus(id,status);else if(kind.equals("rental")&&Set.of("active","closed").contains(status))mapper.rentalStatus(id,status);else throw new BusinessException("400","无效状态");
        feedCache.evictPost(id,kind);
    }
    @Transactional public List<Result> batch(List<MeshContentRequest> requests,String requestKey){String user=actor();String key=requestKey==null?UUID.randomUUID().toString():requestKey;if(!key.matches("[a-zA-Z0-9-]{8,64}"))throw new BusinessException("400","无效批次标识");String hash;try{hash=java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(json.writeValueAsBytes(requests)));}catch(Exception e){throw new IllegalStateException(e);}mapper.beginBatch(user,key,hash);var batch=mapper.lockBatch(user,key);if(!hash.equals(batch.get("hash")))throw new BusinessException("409","该批次已用于其他内容");if(batch.get("result")!=null){try{return json.readValue(batch.get("result").toString(),new com.fasterxml.jackson.core.type.TypeReference<List<Result>>(){});}catch(Exception e){throw new IllegalStateException(e);}}if(requests==null||requests.isEmpty()||requests.size()>20)throw new BusinessException("400","每批可发布 1–20 件商品");List<Result> results=new ArrayList<>();for(var r:requests){r.setKind("market");var result=create(r);if(!Set.of("200","3000","3001").contains(result.getCode()))throw new BusinessException(result.getCode(),result.getMsg());results.add(result);}try{mapper.finishBatch(user,key,json.writeValueAsString(results));}catch(Exception e){throw new IllegalStateException(e);}return results;}
}
