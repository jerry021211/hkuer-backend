package com.hkuer.hkuer;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;

@SpringBootTest(properties = {
    "mesh.mail-mode=local",
    "mesh.cloud-mode=local",
    "mesh.messaging-enabled=false",
    "mesh.local-outbox=true",
    "spring.datasource.url=jdbc:mysql://127.0.0.1:3306/hkuer_mesh_test?useUnicode=true&characterEncoding=utf8&serverTimezone=Asia/Shanghai",
    "spring.data.redis.database=3",
    "mesh.redis-prefix=hkuer:mesh:test:",
    "mesh.dev.root=${HKUER_TEST_ROOT:.local/mesh-test}",
    "mesh.worker-id=2"
})
class HkuerApplicationTests {
    @org.springframework.beans.factory.annotation.Autowired
    private org.springframework.core.env.Environment environment;

    @Test
    void contextLoads() {
    }

    @Test
    void moderationProcessLogIsWrittenAsUtf8ToTheTestRuntime() throws Exception {
        var directory = java.nio.file.Path.of(environment.getRequiredProperty("mesh.moderation.log-dir")).toAbsolutePath().normalize();
        org.junit.jupiter.api.Assertions.assertTrue(directory.startsWith(java.nio.file.Path.of(environment.getRequiredProperty("mesh.dev.root")).toAbsolutePath().normalize()));
        String marker = "test-" + java.util.UUID.randomUUID();
        com.hkuer.hkuer.moderation.ModerationProcessLog.write("LOGGING_TEST", 0, 0, marker, null, "审核日志落盘验证");
        String saved = java.nio.file.Files.readString(directory.resolve("moderation-process.log"), java.nio.charset.StandardCharsets.UTF_8);
        org.junit.jupiter.api.Assertions.assertTrue(saved.contains(marker));
        org.junit.jupiter.api.Assertions.assertTrue(saved.contains("审核日志落盘验证"));
    }

}
