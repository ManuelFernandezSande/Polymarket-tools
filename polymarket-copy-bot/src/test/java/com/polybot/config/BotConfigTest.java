package com.polybot.config;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class BotConfigTest {

    @Test
    void dryRunSoloAceptaTrueOFalse() {
        assertTrue(BotConfig.parseDryRun("true"));
        assertTrue(BotConfig.parseDryRun(" TRUE "));
        assertTrue(BotConfig.parseDryRun(null));      // sin la variable: modo prueba
        assertFalse(BotConfig.parseDryRun("false"));
        assertThrows(IllegalArgumentException.class, () -> BotConfig.parseDryRun("treu"));
        assertThrows(IllegalArgumentException.class, () -> BotConfig.parseDryRun("1"));
        assertThrows(IllegalArgumentException.class, () -> BotConfig.parseDryRun(""));
    }

    @Test
    void laUrlDelRpcNoSaleEnLosLogs() {
        BotConfig c = new BotConfig("https://polygon-mainnet.g.alchemy.com/v2/CLAVESECRETA", List.of("0x1"), 5, 95, 0, true);
        assertEquals("https://polygon-mainnet.g.alchemy.com/***", c.maskedRpcUrl());
        assertFalse(c.maskedRpcUrl().contains("CLAVESECRETA"));
    }
}
