package com.polybot;

import com.polybot.config.BotConfig;
import com.polybot.executor.TradeExecutor;
import com.polybot.logger.TradeLogger;
import com.polybot.model.DetectedTrade;
import com.polybot.monitor.WalletMonitor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.File;
import java.nio.file.Files;
import java.util.List;

public class PolymarketBot {

    private static final Logger log = LoggerFactory.getLogger(PolymarketBot.class);

    public static void main(String[] args) throws Exception {
        if (args.length > 0 && args[0].equals("--test")) {
            runLocalDemo();
            return;
        }

        log.info("=== Polymarket Copy Bot arrancando ===");
        BotConfig config;
        try {
            config = BotConfig.load();
            config.requireMonitorSettings();
        } catch (IllegalArgumentException e) {
            log.error("Configuracion no valida: {}", e.getMessage());
            System.exit(2);
            return;
        }
        log.info("Wallets seguidas: {}", config.getTargetWallets());
        log.info("DRY_RUN: {}", config.isDryRun());

        TradeExecutor executor = new TradeExecutor(config);
        WalletMonitor monitor = new WalletMonitor(config, executor);
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            log.info("Apagando bot...");
            monitor.stop();
        }));
        monitor.start();
    }

    /**
     * Demostracion local: sin claves, sin conexion y siempre en modo prueba. Simula una
     * cuenta que va acumulando compras en un mercado y muestra cuanto compraria el bot en
     * cada tramo, respetando el tope de 4 $ y el minimo de 5 acciones. Escribe en una
     * carpeta temporal y termina.
     */
    private static void runLocalDemo() throws Exception {
        File dir = Files.createTempDirectory("copybot-demo").toFile();
        BotConfig config = new BotConfig(null, List.of(), 5, 95, 0, true);
        TradeExecutor executor = new TradeExecutor(config,
                new TradeLogger(new File(dir, "trades_log.csv")), new File(dir, "estado_copybot.json"));
        log.info("=== DEMO LOCAL (sin claves ni conexion; nada se envia) ===");
        double[][] fills = {{300, 40}, {400, 40}, {1_500, 40}, {3_000, 40}, {20_000, 40}};   // {usdc, precio_cents}
        for (double[] f : fills) {
            executor.execute(new DetectedTrade("0x000000000000000000000000000000000000dEmO", "demo",
                    "123456789", DetectedTrade.Side.YES, f[1], f[0], "0xDEMO"));
        }
        log.info("=== Fin de la demo. CSV de ejemplo: {} ===", new File(dir, "trades_log.csv"));
    }
}
