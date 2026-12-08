package com.hkuer.hkuer.moderation;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.extension.spring.MybatisSqlSessionFactoryBean;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.hkuer.hkuer.entity.DTO.PostInsertRequest;
import com.hkuer.hkuer.entity.PO.ContentModerationTask;
import com.hkuer.hkuer.mapper.userface.*;
import com.hkuer.hkuer.messaging.InteractionOutboxService;
import com.hkuer.hkuer.service.impl.userface.PostServiceImpl;
import com.hkuer.hkuer.service.userface.*;
import com.hkuer.hkuer.utils.*;
import com.zaxxer.hikari.*;
import org.springframework.jdbc.datasource.DelegatingDataSource;
import java.sql.*;
import java.lang.reflect.*;
import java.util.regex.Pattern;
import javax.sql.DataSource;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.amqp.rabbit.core.RabbitAdmin;
import org.springframework.amqp.rabbit.connection.CachingConnectionFactory;
import org.springframework.amqp.rabbit.connection.CorrelationData;
import org.springframework.amqp.rabbit.config.SimpleRabbitListenerEndpoint;
import org.springframework.amqp.core.*;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.support.TransactionTemplate;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicLong;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** Opt-in, real MySQL in uniquely prefixed disposable tables in hkuer_mesh_test. Never migrates the application database or calls cloud APIs. */
@EnabledIfSystemProperty(named="moderation.integration", matches="true")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class PostModerationIntegrationTest {
    private final String prefix = "mod_it_" + UUID.randomUUID().toString().replace("-", "").substring(0,12) + "_";
    private final List<String> tables = List.of("post", "post_content", "post_appeal", "post_meta", "board", "user", "moderation_audit", "outbox_event", "content_moderation_task", "post_submission");
    private HikariDataSource data;
    private DataSource isolated;
    private JdbcTemplate jdbc;
    private TransactionTemplate tx;
    private ContentModerationMapper tasks;
    private PostMapper posts;
    private PostModerationService moderation;
    private PostServiceImpl publishing;
    private ContentSecurityService cloud;
    private SqlSessionTemplate session;
    private final ObjectMapper json = new ObjectMapper().findAndRegisterModules();
    private final AtomicLong ids = new AtomicLong(800000);
    private final Properties properties = new Properties();

    @BeforeAll @SuppressWarnings("unchecked") void setup() throws Exception {
        try (var reader = Files.newBufferedReader(Path.of(System.getProperty("moderation.config", "../../.local/mesh/application-local.properties")))) {
            properties.load(reader);
        }
        HikariConfig config = new HikariConfig();
        config.setJdbcUrl("jdbc:mysql://127.0.0.1:3306/hkuer_mesh_test?useUnicode=true&characterEncoding=utf8&serverTimezone=Asia/Shanghai");
        config.setUsername(properties.getProperty("spring.datasource.username"));
        config.setPassword(properties.getProperty("spring.datasource.password"));
        config.setMaximumPoolSize(8); config.setConnectionTimeout(5000);
        data = new HikariDataSource(config);
        assertEquals("hkuer_mesh_test",new JdbcTemplate(data).queryForObject("SELECT DATABASE()",String.class));
        isolated = new DelegatingDataSource(data) {
            @Override public Connection getConnection() throws SQLException { return connection(super.getConnection()); }
        };
        jdbc = new JdbcTemplate(isolated);
        // Materialize the original schema into prefixed tables, then execute the actual migration SQL.
        for (String migration : List.of("V001__legacy_core.sql","V002__mesh_content.sql","V006__moderation_audit.sql")) {
            String source = Files.readString(Path.of("src/main/resources/db/mesh/"+migration));
            for (String table : tables) {
                var match = Pattern.compile("CREATE TABLE `?" + table + "`?\\s*\\([\\s\\S]*?;",Pattern.CASE_INSENSITIVE).matcher(source);
                if (match.find()) jdbc.execute(match.group());
            }
        }
        jdbc.update("INSERT INTO board(id,slug,name) VALUES(1,'qa','问答')");
        jdbc.update("INSERT INTO user(id,usertype) VALUES('moderation-test-admin',1)");
        for (String migration : List.of("V013__outbox_claim_lease.sql","V014__async_post_moderation.sql")) {
            String source = Files.readString(Path.of("src/main/resources/db/mesh/"+migration));
            for (String statement : source.split(";")) if (!statement.isBlank()) jdbc.execute(statement);
        }
        var configuration = new MybatisConfiguration(); configuration.setMapUnderscoreToCamelCase(true);
        for (var type : List.of(ContentModerationMapper.class,PostMapper.class,OutboxEventMapper.class,UserMapper.class,
                MeshAdminMapper.class,PostContentMapper.class,BoardMapper.class,MeshContentMapper.class)) configuration.addMapper(type);
        var factory = new MybatisSqlSessionFactoryBean(); factory.setDataSource(isolated); factory.setConfiguration(configuration);
        session = new SqlSessionTemplate(Objects.requireNonNull(factory.getObject()));
        tasks = session.getMapper(ContentModerationMapper.class); posts = session.getMapper(PostMapper.class);
        tx = new TransactionTemplate(new DataSourceTransactionManager(isolated));
        var outbox = new InteractionOutboxService(session.getMapper(OutboxEventMapper.class),json,mock(RabbitTemplate.class));
        SnowflakeIdGenerator generator = mock(SnowflakeIdGenerator.class); when(generator.nextId()).thenAnswer(i -> ids.incrementAndGet());
        var adWords = new com.hkuer.hkuer.service.impl.userface.AdSensitiveWordServiceImpl(); adWords.init();
        moderation = new PostModerationService(tasks, posts, session.getMapper(UserMapper.class),outbox,tx,
                mock(ObjectProvider.class),session.getMapper(MeshAdminMapper.class),generator,adWords);
        cloud = mock(ContentSecurityService.class);
        publishing = mock(PostServiceImpl.class,CALLS_REAL_METHODS);
        ReflectionTestUtils.setField(publishing,"postMapper",posts);
        ReflectionTestUtils.setField(publishing,"postContentMapper",session.getMapper(PostContentMapper.class));
        ReflectionTestUtils.setField(publishing,"boardMapper",session.getMapper(BoardMapper.class));
        ReflectionTestUtils.setField(publishing,"attachmentService",mock(AttachmentService.class));
        ReflectionTestUtils.setField(publishing,"contentSecurityService",cloud);
        ReflectionTestUtils.setField(publishing,"moderation",moderation);
        ReflectionTestUtils.setField(publishing,"submissions",new PostSubmissionService(tasks,json));
        ReflectionTestUtils.setField(publishing,"moderationTasks",tasks);
        ReflectionTestUtils.setField(publishing,"idGenerator",generator);
    }

    @BeforeEach void login() { UserContext.setCurrentUserId("moderation-test-author"); reset(cloud); }
    @AfterEach void logout() { UserContext.clear(); }
    @AfterAll void cleanup() {
        if (data == null) return;
        try {
            if (!prefix.matches("mod_it_[0-9a-f]{12}_")) throw new IllegalStateException("Unsafe test prefix");
            JdbcTemplate cleanup = new JdbcTemplate(data);
            for (String table : tables) cleanup.execute("DROP TABLE IF EXISTS " + prefix + table);
        } finally { data.close(); }
    }
    private String rewrite(String sql) {
        for (String table : tables) sql = sql.replaceAll("\\b" + table + "\\b", prefix + table);
        return sql;
    }
    private Connection connection(Connection delegate) {
        return (Connection) Proxy.newProxyInstance(getClass().getClassLoader(),new Class<?>[]{Connection.class},(proxy,method,args)-> {
            try {
                if (args != null && args.length > 0 && args[0] instanceof String sql
                        && (method.getName().equals("prepareStatement") || method.getName().equals("prepareCall"))) args[0]=rewrite(sql);
                Object value = method.invoke(delegate,args);
                if (method.getName().equals("createStatement")) return Proxy.newProxyInstance(getClass().getClassLoader(),new Class<?>[]{Statement.class},(p,m,a)-> {
                    try {
                        if(a!=null && a.length>0 && a[0] instanceof String sql) a[0]=rewrite(sql);
                        return m.invoke(value,a);
                    } catch(InvocationTargetException e) { throw e.getCause(); }
                });
                return value;
            } catch(InvocationTargetException e) { throw e.getCause(); }
        });
    }
    private PostInsertRequest request() {
        var request = new PostInsertRequest(); request.setTitle("测试文章"); request.setContent("安全正文");
        request.setBoardName("问答"); request.setRequestKey(UUID.randomUUID().toString()); return request;
    }
    private long submit(PostInsertRequest request) {
        var result = tx.execute(status -> publishing.insertPost(request));
        assertNotNull(result); assertEquals("3001",result.getCode()); return ((Number)result.getData()).longValue();
    }
    private ModerationMessage message(long id,long version) {
        var task = tasks.current(id,version);
        return new ModerationMessage("event", task.getTaskId(), id, version);
    }
    @Test void submissionSavesContentTaskAndEventWithoutCallingCloudAndReplaysReceipt() {
        var request = request(); long id = submit(request);
        assertEquals(4,posts.selectById(id).getStatus()); assertNotNull(tasks.current(id,1));
        assertEquals(1,jdbc.queryForObject("SELECT COUNT(*) FROM outbox_event WHERE aggregate_id=?",Integer.class,Long.toString(id)));
        assertEquals(id,submit(request));
        assertEquals(1,jdbc.queryForObject("SELECT COUNT(*) FROM content_moderation_task WHERE post_id=?",Integer.class,id));
        verifyNoInteractions(cloud);
    }
    @Test void rollbackRemovesContentTaskOutboxAndReceiptTogether() {
        var request = request();
        long id = tx.execute(status -> {
            long created = ((Number)publishing.insertPost(request).getData()).longValue();
            status.setRollbackOnly(); return created;
        });
        assertNull(posts.selectById(id)); assertNull(tasks.current(id,1));
        assertEquals(0,jdbc.queryForObject("SELECT COUNT(*) FROM outbox_event WHERE aggregate_id=?",Integer.class,Long.toString(id)));
        assertEquals(0,jdbc.queryForObject("SELECT COUNT(*) FROM post_submission WHERE request_key=?",Integer.class,request.getRequestKey()));
    }
    @Test void localBlockSavesReasonWithoutOutboxAndCannotBeConsumedOrRestored() throws Exception {
        var request = request(); request.setTitle("限时抢购"); request.setContent("<p>购买链接在这里</p>");
        long id = submit(request);
        assertEquals(id,submit(request));
        assertEquals(5,posts.selectById(id).getStatus());
        assertFalse(posts.selectById(id).getAdReviewRequired());
        assertEquals("LOCAL_BLOCKED",tasks.current(id,1).getStatus());
        assertTrue(tasks.current(id,1).getReason().contains("购买链接"));
        assertEquals(0,jdbc.queryForObject("SELECT COUNT(*) FROM outbox_event WHERE aggregate_id=?",Integer.class,Long.toString(id)));
        assertEquals("LOCAL_BLOCKED",moderation.status(id).get("reviewStatus"));
        assertEquals(List.of("购买链接","限时抢购"),moderation.status(id).get("matchedAdWords"));
        new PostModerationWorker(moderation,cloud,json).process(message(id,1));
        verifyNoInteractions(cloud);
        assertThrows(com.hkuer.hkuer.exception.BusinessException.class,()->moderation.ensureApproved(id));
        jdbc.update("UPDATE content_moderation_task SET updated_at=TIMESTAMPADD(SECOND,-130,NOW(3)) WHERE post_id=?",id);
        moderation.recover();
        assertEquals("LOCAL_BLOCKED",tasks.current(id,1).getStatus());
    }
    @Test void editingBlockedTextRechecksNewVersionAndCanPublishAfterCloudApproval() throws Exception {
        var request = request(); request.setContent("限时抢购"); long id = submit(request);
        var edit = request(); edit.setContentVersion(1L);
        tx.executeWithoutResult(s -> publishing.updatePost(id,edit));
        assertEquals(4,posts.selectById(id).getStatus());
        assertFalse(posts.selectById(id).getAdReviewRequired());
        assertEquals("QUEUED",tasks.current(id,2).getStatus());
        assertEquals(1,jdbc.queryForObject("SELECT COUNT(*) FROM outbox_event WHERE aggregate_id=?",Integer.class,Long.toString(id)));
        when(cloud.inspectText(anyString())).thenReturn(ModerationResult.pass());
        new PostModerationWorker(moderation,cloud,json).process(message(id,2));
        verify(cloud,times(1)).inspectText(anyString());
        assertEquals(1,posts.selectById(id).getStatus());
    }
    @Test void blockedEditInvalidatesInFlightCloudResultWithoutCreatingNewEvent() {
        long id = submit(request()); var old = moderation.claim(message(id,1));
        var edit = request(); edit.setContentVersion(1L); edit.setContent("广告推广");
        tx.executeWithoutResult(s -> publishing.updatePost(id,edit));
        moderation.finish(old,ModerationResult.pass());
        assertEquals(5,posts.selectById(id).getStatus());
        assertEquals("LOCAL_BLOCKED",tasks.current(id,2).getStatus());
        assertEquals(1,jdbc.queryForObject("SELECT COUNT(*) FROM outbox_event WHERE aggregate_id=?",Integer.class,Long.toString(id)));
    }
    @Test void localManualReleaseQueuesCloudExactlyOnceInsteadOfPublishing() throws Exception {
        var request = request(); request.setContent("这是反刷单提醒"); long id = submit(request);
        assertThrows(com.hkuer.hkuer.exception.BusinessException.class,()->tx.executeWithoutResult(s -> moderation.decide(id,1,true,"误判")));
        UserContext.setCurrentUserId("moderation-test-admin");
        assertThrows(com.hkuer.hkuer.exception.BusinessException.class,()->tx.executeWithoutResult(s -> moderation.decide(id,2,true,"版本已过期")));
        tx.executeWithoutResult(s -> moderation.decide(id,1,false,"请补充说明"));
        assertEquals("LOCAL_BLOCKED",tasks.current(id,1).getStatus());
        tx.executeWithoutResult(s -> moderation.decide(id,1,true,"反诈骗提醒，关键词误判"));
        assertEquals(4,posts.selectById(id).getStatus());
        assertEquals("QUEUED",tasks.current(id,1).getStatus());
        assertThrows(com.hkuer.hkuer.exception.BusinessException.class,()->moderation.ensureApproved(id));
        assertThrows(com.hkuer.hkuer.exception.BusinessException.class,()->tx.executeWithoutResult(s -> moderation.decide(id,1,true,"重复点击")));
        assertEquals(1,jdbc.queryForObject("SELECT COUNT(*) FROM outbox_event WHERE aggregate_id=?",Integer.class,Long.toString(id)));
        when(cloud.inspectText(anyString())).thenReturn(ModerationResult.pass());
        new PostModerationWorker(moderation,cloud,json).process(message(id,1));
        verify(cloud,times(1)).inspectText(anyString());
        assertEquals(1,posts.selectById(id).getStatus());
    }
    @Test void localBlockRollsBackWithContentAndReceipt() {
        var request = request(); request.setContent("限时抢购");
        long id = tx.execute(s -> { long created=((Number)publishing.insertPost(request).getData()).longValue(); s.setRollbackOnly(); return created; });
        assertNull(posts.selectById(id)); assertNull(tasks.current(id,1));
        assertEquals(0,jdbc.queryForObject("SELECT COUNT(*) FROM post_submission WHERE request_key=?",Integer.class,request.getRequestKey()));
    }
    @Test void everydayCommunityWordsAreNotLocalBlockers() {
        var request = request(); request.setTitle("免费分享招聘信息");
        request.setContent("有兴趣可以联系，欢迎关注评论，graduate student sale link");
        long everydayId = submit(request);
        assertEquals("QUEUED",tasks.current(everydayId,1).getStatus());
        assertEquals(4,posts.selectById(everydayId).getStatus());
    }
    @Test void lateApprovalCannotPublishEditedVersionAndDuplicateCompletionIsHarmless() {
        long id = submit(request()); var old = moderation.claim(message(id,1));
        var edit = request(); edit.setContentVersion(1L); edit.setContent("修改后的正文");
        assertEquals("3001",tx.execute(status -> publishing.updatePost(id,edit)).getCode());
        moderation.finish(old,ModerationResult.pass());
        assertEquals(4,posts.selectById(id).getStatus());
        var current = moderation.claim(message(id,2)); moderation.finish(current,ModerationResult.pass());
        moderation.finish(current,new ModerationResult(ModerationResult.Outcome.REJECT,"stale",null));
        assertEquals(1,posts.selectById(id).getStatus());
        assertEquals("APPROVED",tasks.current(id,2).getStatus());
    }
    @Test void leaseRecoveryRejectsOldOwnerAndRetryFailureDoesNotPublish() {
        long id = submit(request()); var message = message(id,1); var old = moderation.claim(message);
        jdbc.update("UPDATE content_moderation_task SET lease_until=TIMESTAMPADD(SECOND,-1,NOW(3)) WHERE task_id=?",old.getTaskId());
        moderation.recover(); var current = moderation.claim(message);
        moderation.finish(old,ModerationResult.pass()); assertEquals(4,posts.selectById(id).getStatus());
        moderation.finish(current,new ModerationResult(ModerationResult.Outcome.RETRY,"timeout",null));
        assertEquals("RETRY_WAIT",tasks.current(id,1).getStatus()); assertEquals(4,posts.selectById(id).getStatus());
        assertNull(moderation.claim(message));
        jdbc.update("UPDATE content_moderation_task SET next_retry_at=TIMESTAMPADD(SECOND,-1,NOW(3)) WHERE task_id=?",old.getTaskId());
        moderation.recover(); assertEquals("QUEUED",tasks.current(id,1).getStatus());
    }
    @Test void concurrentMessagesOnlyGrantOneClaim() throws Exception {
        long id = submit(request()); var event = message(id,1);
        ExecutorService pool = Executors.newFixedThreadPool(6);
        try {
            List<Callable<ContentModerationTask>> calls = Collections.nCopies(6,() -> moderation.claim(event));
            int claimed = 0;
            for (var future : pool.invokeAll(calls)) if (future.get() != null) claimed++;
            assertEquals(1,claimed);
        } finally { pool.shutdownNow(); }
    }
    @Test void adHoldIsPreservedAcrossRepeatedEdits() {
        long id = submit(request());
        jdbc.update("UPDATE post SET status=3,ad_review_required=true WHERE id=?",id);
        var edit = request(); edit.setContentVersion(1L);
        tx.execute(status -> publishing.updatePost(id,edit));
        edit.setContentVersion(2L); tx.execute(status -> publishing.updatePost(id,edit));
        var current = moderation.claim(message(id,3)); moderation.finish(current,ModerationResult.pass());
        assertEquals(3,posts.selectById(id).getStatus());
    }

    @Test void unavailableBrokerDoesNotGenerateMoreOutboxEventsForQueuedTask() {
        long id = submit(request());
        jdbc.update("UPDATE content_moderation_task SET updated_at=TIMESTAMPADD(SECOND,-130,NOW(3)) WHERE post_id=?",id);
        moderation.recover();
        assertEquals(1,jdbc.queryForObject("SELECT COUNT(*) FROM outbox_event WHERE aggregate_id=?",Integer.class,Long.toString(id)));
        jdbc.update("UPDATE outbox_event SET status='PUBLISHED' WHERE aggregate_id=?",Long.toString(id));
        moderation.recover();
        assertEquals(2,jdbc.queryForObject("SELECT COUNT(*) FROM outbox_event WHERE aggregate_id=?",Integer.class,Long.toString(id)));
    }

    @Test void permanentFailureRequiresAdminAndManualDecisionDefeatsLateWorker() {
        long id = submit(request()); var first = moderation.claim(message(id,1));
        moderation.finish(first,new ModerationResult(ModerationResult.Outcome.ERROR,"invalid credentials","request"));
        assertEquals("NEEDS_ATTENTION",tasks.current(id,1).getStatus());
        assertThrows(com.hkuer.hkuer.exception.BusinessException.class,()->tx.executeWithoutResult(s -> moderation.retry(id,1)));
        UserContext.setCurrentUserId("moderation-test-admin");
        tx.executeWithoutResult(s -> moderation.retry(id,1));
        var current = moderation.claim(message(id,1));
        assertEquals(1,current.getAttempts());
        tx.executeWithoutResult(s -> moderation.decide(id,1,false,"人工检查未通过"));
        moderation.finish(current,ModerationResult.pass());
        assertEquals(5,posts.selectById(id).getStatus());
        assertEquals("REJECTED",tasks.current(id,1).getStatus());
        assertEquals(1,jdbc.queryForObject("SELECT COUNT(*) FROM moderation_audit WHERE target_id=?",Integer.class,id));
        assertThrows(com.hkuer.hkuer.exception.BusinessException.class,()->moderation.ensureApproved(id));
    }

    @Test void idempotencyUsesMapContentRegardlessOfInsertionOrderAndRejectsChangedPayload() {
        var submissions = new PostSubmissionService(tasks,json);
        String key = UUID.randomUUID().toString();
        var original = new LinkedHashMap<String,Object>(); original.put("id",1); original.put("content","text");
        var reordered = new LinkedHashMap<String,Object>(); reordered.put("content","text"); reordered.put("id",1);
        tx.executeWithoutResult(s -> {
            assertNull(submissions.replay("EDIT",key,original));
            submissions.complete("EDIT",key,com.hkuer.hkuer.common.Result.error("3001","saved",1L));
        });
        assertEquals(1L,tx.execute(s -> submissions.replay("EDIT",key,reordered)).getData());
        reordered.put("content","different");
        assertThrows(com.hkuer.hkuer.exception.BusinessException.class,()->tx.execute(s -> submissions.replay("EDIT",key,reordered)));
    }

    @Test @EnabledIfSystemProperty(named="moderation.rabbit.integration", matches="true")
    void realRabbitDeliveryCommitsOnceAndMalformedMessageGoesToIsolatedDeadQueue() throws Exception {
        var connection = new CachingConnectionFactory(properties.getProperty("spring.rabbitmq.host","127.0.0.1"),
                Integer.parseInt(properties.getProperty("spring.rabbitmq.port","5672")));
        connection.setUsername(properties.getProperty("spring.rabbitmq.username","guest"));
        connection.setPassword(properties.getProperty("spring.rabbitmq.password","guest"));
        connection.setVirtualHost(properties.getProperty("spring.rabbitmq.virtual-host","/"));
        connection.setPublisherConfirmType(CachingConnectionFactory.ConfirmType.CORRELATED);
        connection.setPublisherReturns(true);
        var admin = new RabbitAdmin(connection);
        String exchange = prefix+"events", queue = prefix+"moderation", dlx = prefix+"dlx", dlq = prefix+"dead";
        var endpoint = new SimpleRabbitListenerEndpoint(); endpoint.setId(prefix); endpoint.setQueueNames(queue);
        var security = mock(ContentSecurityService.class); when(security.inspectText(anyString())).thenReturn(ModerationResult.pass());
        var worker = new PostModerationWorker(moderation,security,json);
        var completed = new CountDownLatch(2);
        endpoint.setMessageListener(message -> {
            try { worker.consume(message); completed.countDown(); }
            catch (Exception e) { throw new IllegalStateException("Moderation test listener failed",e); }
        });
        var container = new ModerationConsumerConfig().moderationListenerFactory(connection,true,false,1).createListenerContainer(endpoint);
        try {
            admin.declareExchange(new TopicExchange(exchange,false,false)); admin.declareExchange(new DirectExchange(dlx,false,false));
            admin.declareQueue(QueueBuilder.durable(queue).deadLetterExchange(dlx).deadLetterRoutingKey("dead").build());
            admin.declareQueue(QueueBuilder.durable(dlq).build());
            admin.declareBinding(new Binding(queue,Binding.DestinationType.QUEUE,exchange,ModerationMessage.ROUTING_KEY,null));
            admin.declareBinding(new Binding(dlq,Binding.DestinationType.QUEUE,dlx,"dead",null));
            container.afterPropertiesSet(); container.start();
            var rabbit = new RabbitTemplate(connection); rabbit.setMandatory(true);
            long id = submit(request()); var event = message(id,1);
            var confirmation = new CorrelationData(UUID.randomUUID().toString());
            var body = new Message(json.writeValueAsBytes(event),new MessageProperties());
            rabbit.send(exchange,ModerationMessage.ROUTING_KEY,body,confirmation);
            assertTrue(confirmation.getFuture().get(5,TimeUnit.SECONDS).isAck()); assertNull(confirmation.getReturned());
            rabbit.send(exchange,ModerationMessage.ROUTING_KEY,body);
            assertTrue(completed.await(10,TimeUnit.SECONDS));
            assertEquals(1,posts.selectById(id).getStatus()); verify(security,times(1)).inspectText(anyString());
            rabbit.send(exchange,ModerationMessage.ROUTING_KEY,new Message("invalid JSON".getBytes(),new MessageProperties()));
            assertNotNull(rabbit.receive(dlq,10000));
        } finally {
            container.stop();
            admin.deleteQueue(queue); admin.deleteQueue(dlq); admin.deleteExchange(exchange); admin.deleteExchange(dlx);
            connection.destroy();
        }
    }
}
