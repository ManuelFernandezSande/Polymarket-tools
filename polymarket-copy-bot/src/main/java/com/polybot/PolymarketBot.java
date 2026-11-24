package com.polybot;

import com.polybot.config.BotConfig;
import com.polybot.executor.MarketResolver;
import com.polybot.executor.OrderGateway;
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
        OrderGateway noOrders = new OrderGateway() {   // en modo prueba nunca se llama
            public OrderGateway.Result buy(String t, double p, double a, boolean v3) { throw new IllegalStateException(); }
            public OrderGateway.Result status(String id) { throw new IllegalStateException(); }
        };
        MarketResolver oneMarket = token -> "mercado-demo";   // los dos tokens son del mismo mercado
        TradeExecutor executor = new TradeExecutor(config, new TradeLogger(new File(dir, "trades_log_simulacion.csv")),
                new File(dir, "estado_copybot_simulacion.json"), noOrders, oneMarket);
        log.info("=== DEMO LOCAL (sin claves ni conexion; nada se envia) ===");
        // {usdc, precio_cents, lado}: la cuenta seguida compra Si y luego No del MISMO mercado
        Object[][] fills = {{300.0, 40.0, "si"}, {1_700.0, 40.0, "si"}, {3_000.0, 40.0, "si"}, {20_000.0, 9.0, "no"}};
        for (Object[] f : fills) {
            String token = f[2].equals("si") ? "111" : "222";
            executor.execute(new DetectedTrade("0x000000000000000000000000000000000000dEmO", "demo",
                    token, DetectedTrade.Side.YES, (double) f[1], (double) f[0], "0xDEMO"));
        }
        log.info("=== Fin de la demo: el tope de 4 $ es para todo el mercado, sumando Si y No. CSV: {} ===",
                new File(dir, "trades_log_simulacion.csv"));
    }
}
