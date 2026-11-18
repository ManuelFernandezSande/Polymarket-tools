package com.polybot.logger;

import com.polybot.model.DetectedTrade;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.FileWriter;
import java.io.IOException;
import java.io.PrintWriter;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;

/**
 * Guarda cada apuesta simulada en un fichero CSV para analizar después.
 * Fichero: trades_log.csv en la misma carpeta que el bot.
 */
public class TradeLogger {

    private static final Logger log = LoggerFactory.getLogger(TradeLogger.class);
    private static final String FILE = "trades_log.csv";
    private static final DateTimeFormatter FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    public TradeLogger() {
        try {
            java.io.File f = new java.io.File(FILE);
            if (!f.exists()) {
                try (PrintWriter pw = new PrintWriter(new FileWriter(FILE, true))) {
                    pw.println("fecha,wallet_origen,mercado,lado,precio_cents,usdc_ellos,usdc_nosotros,tx_hash");
                }
                log.info("Fichero de log creado: {}", FILE);
            }
        } catch (IOException e) {
            log.error("No se pudo crear el fichero de log: {}", e.getMessage());
        }
    }

    public synchronized void log(DetectedTrade trade, double ourBet) {
        String fecha = LocalDateTime.now().format(FMT);
        // Locale.US: punto decimal, para que las comas solo separen columnas
        String linea = String.format(java.util.Locale.US, "%s,%s,%s,%s,%.1f,%.2f,%.2f,%s",
                fecha,
                trade.getSourceWallet(),
                trade.getMarketId(),
                trade.getSide(),
                trade.getPriceCents(),
                trade.getAmountUsdc(),
                ourBet,
                trade.getTxHash()
        );

        try (PrintWriter pw = new PrintWriter(new FileWriter(FILE, true))) {
            pw.println(linea);
            log.info("Trade guardado en log: {}", linea);
        } catch (IOException e) {
            log.error("Error escribiendo en log: {}", e.getMessage());
        }
    }
}
