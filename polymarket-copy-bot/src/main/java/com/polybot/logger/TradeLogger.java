package com.polybot.logger;

import com.polybot.model.DetectedTrade;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.File;
import java.io.FileWriter;
import java.io.IOException;
import java.io.PrintWriter;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;

/**
 * Guarda cada decision de compra en un CSV, separando lo SOLICITADO de lo EJECUTADO.
 * Fichero por defecto: trades_log.csv en la carpeta desde la que se arranca el bot.
 *
 * Columnas: fecha, wallet_origen, mercado, token, exchange, precio_visto_cents, usdc_ellos_acumulado,
 * tope_tramo_usdc, precio_limite, usdc_solicitado, estado, acciones_llenadas,
 * usdc_pagado, order_id, tx_origen
 * Estados: SIMULADA, LLENADA, PARCIAL, SIN_CONTRAPARTIDA, CANCELADA, PENDIENTE, DESCONOCIDO,
 * ERROR, OMITIDA: <motivo>
 */
public class TradeLogger {

    private static final Logger log = LoggerFactory.getLogger(TradeLogger.class);
    private static final DateTimeFormatter FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    private static final String HEADER = "fecha,wallet_origen,mercado,token,exchange,precio_visto_cents,usdc_ellos_acumulado,"
            + "tope_tramo_usdc,precio_limite,usdc_solicitado,estado,acciones_llenadas,usdc_pagado,order_id,tx_origen";
    private final File file;

    public TradeLogger() {
        this(new File("trades_log.csv"));
    }

    public TradeLogger(File file) {
        this.file = file;
        try {
            if (file.exists()) {   // no mezclar filas con columnas distintas en un CSV de una version anterior
                String first;
                try (java.util.stream.Stream<String> lines = java.nio.file.Files.lines(file.toPath())) {
                    first = lines.findFirst().orElse("");
                }
                if (!first.equals(HEADER)) {
                    throw new IllegalStateException(file + " tiene columnas de otra version del bot. "
                            + "Renombralo o muevelo antes de arrancar.");
                }
            } else {
                try (PrintWriter pw = new PrintWriter(new FileWriter(file, true))) {
                    pw.println(HEADER);
                }
            }
        } catch (IOException e) {
            log.error("No se pudo crear {}: {}", file, e.getMessage());
        }
    }

    public synchronized void log(DetectedTrade trade, String market, double theirTotal, double tierTotal, double limitPrice,
                                 double requestedUsdc, String status, double filledShares, double paidUsdc,
                                 String orderId) {
        String line = String.format(java.util.Locale.US, "%s,%s,%s,%s,%s,%.2f,%.2f,%.2f,%.2f,%.2f,%s,%.4f,%.4f,%s,%s",
                LocalDateTime.now().format(FMT), trade.getSourceWallet(), market, trade.getTokenId(), trade.getExchange(),
                trade.getPriceCents(), theirTotal, tierTotal, limitPrice, requestedUsdc,
                status.replace(",", ";"), filledShares, paidUsdc, orderId, trade.getTxHash());
        try (PrintWriter pw = new PrintWriter(new FileWriter(file, true))) {
            pw.println(line);
        } catch (IOException e) {
            log.error("Error escribiendo en {}: {}", file, e.getMessage());
        }
    }
}
