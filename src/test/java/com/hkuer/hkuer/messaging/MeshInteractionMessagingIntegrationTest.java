package com.hkuer.hkuer.messaging;

import com.hkuer.hkuer.config.RabbitMqConfig;
import com.hkuer.hkuer.service.userface.ViewCountService;
import com.hkuer.hkuer.utils.JwtUtil;
import com.hkuer.hkuer.utils.CookieUtil;
import com.jayway.jsonpath.JsonPath;
import com.hkuer.hkuer.utils.SnowflakeIdGenerator;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockCookie;
import org.springframework.scheduling.annotation.ScheduledAnnotationBeanPostProcessor;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.UUID;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/** Opt-in: real test MySQL/Redis and the isolated hkuer-mesh-test RabbitMQ vhost. */
@EnabledIfSystemProperty(named="mesh.messaging.integration",matches="true")
@SpringBootTest(properties={
        "mesh.mail-mode=local","mesh.cloud-mode=local","mesh.worker-id=2",
        "spring.datasource.url=jdbc:mysql://127.0.0.1:3306/hkuer_mesh_test?useUnicode=true&characterEncoding=utf8&serverTimezone=Asia/Shanghai",
        "spring.data.redis.database=3","mesh.redis-prefix=hkuer:mesh:test:",
        "mesh.dev.root=${HKUER_TEST_ROOT:.local/mesh-test}",
        "mesh.messaging-enabled=true","mesh.local-outbox=false",
        "spring.rabbitmq.virtual-host=hkuer-mesh-test"
})
@AutoConfigureMockMvc
@DirtiesContext
class MeshInteractionMessagingIntegrationTest {
    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate jdbc;
    @Autowired StringRedisTemplate redis;
    @Autowired RabbitTemplate rabbit;
    @Autowired InteractionOutboxService outbox;
    @Autowired JwtUtil jwt;
    @Autowired SnowflakeIdGenerator ids;
    @Autowired ScheduledAnnotationBeanPostProcessor scheduling;
    // Page-view aggregation is unrelated to this fixture; all interaction dependencies are real.
    @MockitoBean ViewCountService views;
    private long postId;
    private String user;
    private Cookie cookie;
    private String likeKey, favoriteKey;

    @BeforeEach
    void setup() {
        // Publish explicitly so the test can prove the consumer, rather than afterCommit, deletes a key.
        scheduling.destroy();
        assertEquals("hkuer_mesh_test",jdbc.queryForObject("SELECT DATABASE()",String.class));
        user="mq-test-"+UUID.randomUUID();postId=ids.nextId();
        jdbc.update("INSERT INTO user(id,username,nickname) VALUES(?,?,?)",user,user,"MQ regression");
        jdbc.update("INSERT INTO post(id,board_id,author_id,title,status) VALUES(?,1,?,?,1)",postId,user,user);
        jdbc.update("INSERT INTO post_meta(post_id,kind,anonymous,images,tags) VALUES(?,'qa',true,'[]','[]')",postId);
        jdbc.update("INSERT INTO post_content(post_id,content_md) VALUES(?,'private fixture body')",postId);
        cookie=new Cookie("mesh_access_token",jwt.generateAccessToken(user));
        likeKey="hkuer:cache:like:state:"+user+":"+postId;
        favoriteKey="hkuer:cache:favorite:state:"+user+":"+postId;
    }

    @AfterEach
    void cleanup() {
        redis.delete(java.util.List.of(likeKey,favoriteKey));
        redis.opsForZSet().remove("online:users",user);
        jdbc.update("DELETE FROM outbox_event WHERE aggregate_id=?",Long.toString(postId));
        jdbc.update("DELETE FROM post_like WHERE target_id=?",postId);
        jdbc.update("DELETE FROM post_favorite WHERE target_id=?",postId);
        jdbc.update("DELETE FROM post_meta WHERE post_id=?",postId);
        jdbc.update("DELETE FROM post_content WHERE post_id=?",postId);
        jdbc.update("DELETE FROM post WHERE id=?",postId);
        jdbc.update("DELETE FROM user WHERE id=?",user);
    }

    @Test
    void pageReadsAndWritesRoundTripThroughMysqlOutboxRabbitAndRedis() throws Exception {
        var bootstrap = mvc.perform(get("/user/csrf")).andExpect(status().isOk()).andReturn().getResponse();
        MockCookie csrf = bootstrap.getHeaders("Set-Cookie").stream().map(MockCookie::parse)
                .filter(value -> "XSRF-TOKEN".equals(value.getName())).findFirst().orElseThrow();
        assertFalse(csrf.isHttpOnly());
        assertFalse(csrf.getValue().isBlank());
        assertEquals(csrf.getValue(), JsonPath.<String>read(bootstrap.getContentAsString(), "$.data.csrfToken"));
        mvc.perform(get("/mesh/public/content").param("keyword",user).cookie(cookie))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.records[0].liked").value(false))
                .andExpect(jsonPath("$.data.records[0].favorited").value(false))
                .andExpect(jsonPath("$.data.records[0].authorId").doesNotExist());
        assertEquals("0",redis.opsForValue().get(likeKey));
        detail(false,false);
        assertEquals("0",redis.opsForValue().get(likeKey));
        assertEquals("0",redis.opsForValue().get(favoriteKey));
        mvc.perform(post("/like/do").param("targetId", Long.toString(postId)).cookie(cookie, csrf)
                        .header("Origin", "http://localhost:5173"))
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.msg").value("Invalid or missing CSRF token"));
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM post_like WHERE target_id=?", Integer.class, postId));
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM outbox_event WHERE aggregate_id=?", Integer.class, Long.toString(postId)));
        assertEquals("0", redis.opsForValue().get(likeKey));
        for(String operation:java.util.List.of("like/do","favorite/do","like/undo","favorite/undo")) {
            String key=operation.startsWith("like")?likeKey:favoriteKey;
            mvc.perform(post("/"+operation).param("targetId",Long.toString(postId))
                            .cookie(cookie, csrf)
                            .header("Origin", "http://localhost:5173").header(CookieUtil.CSRF_HEADER_NAME, csrf.getValue()))
                    .andExpect(jsonPath("$.code").value("200"));
            assertNull(redis.opsForValue().get(key),"Committed write must evict before the response");
            redis.opsForValue().set(key,"stale",Duration.ofMinutes(1));
            outbox.publishPendingEvents();
            await().atMost(Duration.ofSeconds(10)).untilAsserted(() -> {
                assertNull(redis.opsForValue().get(key),"Rabbit consumer must delete the sentinel");
                assertEquals(0,jdbc.queryForObject("SELECT COUNT(*) FROM outbox_event WHERE aggregate_id=? AND status<>'PUBLISHED'",Integer.class,Long.toString(postId)));
            });
            boolean liked=jdbc.queryForObject("SELECT COUNT(*) FROM post_like WHERE target_id=?",Integer.class,postId)>0;
            boolean favorited=jdbc.queryForObject("SELECT COUNT(*) FROM post_favorite WHERE target_id=?",Integer.class,postId)>0;
            detail(liked,favorited);
            assertEquals(liked?"1":"0",redis.opsForValue().get(likeKey));
            assertEquals(favorited?"1":"0",redis.opsForValue().get(favoriteKey));
        }
        assertEquals(4,jdbc.queryForObject("SELECT COUNT(*) FROM outbox_event WHERE aggregate_id=?",Integer.class,Long.toString(postId)));
        mvc.perform(get("/mesh/public/content/"+postId))
                .andExpect(jsonPath("$.data.liked").value(false))
                .andExpect(jsonPath("$.data.locked").value(true))
                .andExpect(jsonPath("$.data.content").value(""))
                .andExpect(jsonPath("$.data.authorId").doesNotExist());
        mvc.perform(get("/like/is-liked").param("targetId",Long.toString(postId)).cookie(cookie))
                .andExpect(jsonPath("$.data").value(false));
    }

    @Test
    void invalidMessageExhaustsRetriesIntoDeadLetterQueue() {
        MessageProperties properties=new MessageProperties();
        properties.setContentType("application/json");
        properties.setMessageId(user);
        rabbit.send(RabbitMqConfig.EVENT_EXCHANGE,"interaction.test.invalid",
                new Message("invalid-json".getBytes(StandardCharsets.UTF_8),properties));
        await().atMost(Duration.ofSeconds(15)).untilAsserted(() -> {
            Message dead=rabbit.receive(RabbitMqConfig.DEAD_QUEUE);
            assertNotNull(dead);
            assertEquals(user,dead.getMessageProperties().getMessageId());
        });
    }

    private void detail(boolean liked,boolean favorited) throws Exception {
        mvc.perform(get("/mesh/public/content/"+postId).cookie(cookie))
                .andExpect(jsonPath("$.code").value("200"))
                .andExpect(jsonPath("$.data.liked").value(liked))
                .andExpect(jsonPath("$.data.favorited").value(favorited))
                .andExpect(jsonPath("$.data.authorId").doesNotExist());
    }
}
