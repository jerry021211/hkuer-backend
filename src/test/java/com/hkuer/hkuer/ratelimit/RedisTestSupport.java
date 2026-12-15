package com.hkuer.hkuer.ratelimit;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.io.IOException;
import java.net.ServerSocket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static org.awaitility.Awaitility.await;

public abstract class RedisTestSupport {
    @TempDir static Path directory;
    private static Process server;
    protected static LettuceConnectionFactory connections;
    protected static StringRedisTemplate redis;

    @BeforeAll
    protected static void startRedis() throws Exception {
        int port;
        try (var socket = new ServerSocket(0)) {
            port = socket.getLocalPort();
        }
        String password = UUID.randomUUID().toString();
        Path config = directory.resolve("redis.conf");
        Files.writeString(config, "bind 127.0.0.1\nport " + port + "\nsave \"\"\nappendonly no\nrequirepass " + password);
        try {
            // Inherit the working directory to avoid locking the temp directory on Windows.
            server = new ProcessBuilder("redis-server", config.toString())
                    .redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
        } catch (IOException ex) {
            Assumptions.abort("Local redis-server executable unavailable: " + ex.getMessage());
        }
        RedisStandaloneConfiguration endpoint = new RedisStandaloneConfiguration("127.0.0.1", port);
        endpoint.setPassword(password);
        connections = new LettuceConnectionFactory(endpoint);
        connections.afterPropertiesSet();
        redis = new StringRedisTemplate(connections);
        await().atMost(Duration.ofSeconds(15)).ignoreExceptions().until(() -> {
            try (var connection = connections.getConnection()) {
                return "PONG".equals(connection.ping());
            }
        });
    }

    @AfterAll
    protected static void stopRedis() throws Exception {
        try {
            if (connections != null) connections.destroy();
        } finally {
            if (server != null) {
                server.descendants().forEach(ProcessHandle::destroyForcibly);
                server.destroyForcibly().waitFor(5, TimeUnit.SECONDS);
            }
        }
    }
}
