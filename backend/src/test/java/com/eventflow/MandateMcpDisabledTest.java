package com.eventflow;

import static org.junit.jupiter.api.Assertions.*;

import io.modelcontextprotocol.server.McpSyncServer;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.context.ApplicationContext;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;
import org.springframework.test.context.TestPropertySource;

/**
 * Verifies default-off safety: when upgrade.mcp.enabled=false (default),
 * no MCP server or transport beans are created, while M1 TradeMandates and ordinary Trading stay intact.
 */
@SpringBootTest
@TestPropertySource(properties = {
    "spring.datasource.url=jdbc:h2:mem:m2_mcp_disabled;MODE=MySQL;DB_CLOSE_DELAY=-1;DATABASE_TO_LOWER=TRUE",
    "spring.datasource.driver-class-name=org.h2.Driver",
    "spring.datasource.username=sa",
    "spring.datasource.password=",
    "spring.flyway.enabled=false",
    "upgrade.auth-secret=test-only-0123456789-0123456789-0123456789",
    "upgrade.mcp.enabled=false",
    "upgrade.mandates.enabled=true",
    "upgrade.jobs=false",
    "upgrade.assistant.jobs=false",
    "upgrade.reconciliation.enabled=false"
})
class MandateMcpDisabledTest {
    @Autowired ApplicationContext ctx;
    @Autowired TradeMandates tradeMandates;
    @Autowired Trading trading;

    @MockBean OrderMessages orderMessages;
    @MockBean StringRedisTemplate stringRedisTemplate;
    @MockBean RedisMessageListenerContainer shopInvalidationListener;

    @Test
    void mcpDisabledByDefaultWithoutImpactingMandatesOrTrading() {
        assertTrue(ctx.getBeansOfType(McpSyncServer.class).isEmpty(), "McpSyncServer must not load when upgrade.mcp.enabled=false");
        assertNotNull(tradeMandates);
        assertNotNull(trading);
    }
}
