package com.polybot;

import com.polybot.config.BotConfig;
import com.polybot.executor.TradeExecutor;
import com.polybot.model.DetectedTrade;
import com.polybot.monitor.WalletMonitor;
import com.polybot.parser.PolymarketParser;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class PolymarketBot {

    private static final Logger log = LoggerFactory.getLogger(PolymarketBot.class);

    public static void main(String[] args) throws Exception {
        log.info("=== Polymarket Copy Bot arrancando ===");

        BotConfig config = BotConfig.load();
        log.info("Wallets objetivo: {}", config.getTargetWallets());
        log.info("Modo DRY_RUN: {}", config.isDryRun());

        PolymarketParser parser   = new PolymarketParser();
        TradeExecutor    executor = new TradeExecutor(config);
        WalletMonitor    monitor  = new WalletMonitor(config, parser, executor);

        // --- SIMULACION DE PRUEBA ---
        // Lanza una apuesta falsa al arrancar para verificar que el logging funciona.
        // Puedes borrar este bloque cuando ya hayas verificado que todo funciona.
        if (args.length > 0 && args[0].equals("--test")) {
            log.info("=== Modo TEST: simulando apuesta de prueba ===");
            DetectedTrade testTrade = new DetectedTrade(
                    "0x0000000000000000000000000000000000000000",  // wallet origen (placeholder en modo test)
                    "mercado-test-elecciones",                       // mercado
                    "12345",                                   // tokenId
                    DetectedTrade.Side.YES,                          // lado
                    65.0,                                            // precio en cents
                    600.0,                                           // USDC apostados por ellos (>= 500 para cruzar el primer umbral)
                    "0xTEST_TX_HASH_1234567890"                     // tx hash
            );
            executor.execute(testTrade);
            log.info("=== Test completado. Revisa trades_log.csv ===");
        }
        // --- FIN SIMULACION ---

        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            log.info("Apagando bot...");
            monitor.stop();
        }));

        monitor.start();
    }
}
