package com.polybot.executor;

import com.polybot.config.BotConfig;
import com.polybot.logger.TradeLogger;
import com.polybot.model.DetectedTrade;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ConcurrentHashMap;
import java.util.Map;

public class TradeExecutor {

    private static final Logger log = LoggerFactory.getLogger(TradeExecutor.class);
    private static final String PYTHON_SCRIPT = "place_order.py";

    // Tolerancia maxima de precio: pagar hasta 1 cent mas del precio detectado
    private static final double PRICE_TOLERANCE_CENTS = 1.0;

    // Umbrales progresivos: lo que lleva apostado la cuenta seguida en un mercado (THRESHOLDS)
    // y lo que llevamos apostado nosotros en total al cruzar cada nivel (TARGET_TOTALS)
    private static final double[] THRESHOLDS    = { 500, 2_000, 5_000, 20_000 };
    private static final double[] TARGET_TOTALS = { 1.0,   2.0,   3.0,    4.0 };

    private final BotConfig config;
    private final TradeLogger tradeLogger;

    // Total acumulado por tokenId+side
    private final Map<String, Double> accumulatedTotals = new ConcurrentHashMap<>();
    // Cuanto ya hemos apostado por tokenId+side (para saber en que tramo estamos)
    private final Map<String, Double> alreadyBet = new ConcurrentHashMap<>();
    // Guarda el primer trade para datos (wallet, precio, etc.)
    private final Map<String, DetectedTrade> firstTrades = new ConcurrentHashMap<>();

    public TradeExecutor(BotConfig config) {
        this.config = config;
        this.tradeLogger = new TradeLogger();

        if (!config.isDryRun()) {
            log.info("Modo PRODUCCION - ordenes via py_clob_client (Python)");
        }
    }

    // synchronized: varios fills pueden llegar a la vez y no queremos apostar dos veces el mismo tramo
    public synchronized void execute(DetectedTrade trade) {
        if (!passesFilters(trade))
            return;

        String betKey = trade.getTokenId() + ":" + trade.getSide();

        // Acumular el monto de este fill
        accumulatedTotals.merge(betKey, trade.getAmountUsdc(), Double::sum);
        firstTrades.putIfAbsent(betKey, trade);
        alreadyBet.putIfAbsent(betKey, 0.0);

        double totalAccumulated = accumulatedTotals.get(betKey);
        double totalAlreadyBet = alreadyBet.get(betKey);

        // Calcular cuanto deberiamos haber apostado en total segun el acumulado
        double targetBet = calculateTargetBet(totalAccumulated);

        // Si ya apostamos lo suficiente para este tramo, no hacer nada
        if (targetBet <= totalAlreadyBet) {
            return;
        }

        // Apostar la diferencia hasta el total del nuevo tramo
        double increment = targetBet - totalAlreadyBet;
        alreadyBet.put(betKey, targetBet);

        DetectedTrade refTrade = firstTrades.get(betKey);
        double originalPrice = trade.getPriceCents();
        double orderPrice = originalPrice + PRICE_TOLERANCE_CENTS;

        if (orderPrice > config.getMaxPriceCents()) {
            orderPrice = config.getMaxPriceCents();
        }

        String accion = trade.getSide() == DetectedTrade.Side.YES ? "COMPRA" : "VENTA";
        int thresholdsCrossed = countThresholdsCrossed(totalAccumulated);

        tradeLogger.log(trade, increment);

        log.info("");
        log.info("==================================================");
        if (config.isDryRun()) {
            log.info("  APUESTA DETECTADA [SIMULACION]");
        } else {
            log.info("  EJECUTANDO APUESTA REAL (tramo {}/{})", thresholdsCrossed, THRESHOLDS.length);
        }
        log.info("  Wallet  : ...{}", refTrade.getSourceWallet().substring(refTrade.getSourceWallet().length() - 8));
        log.info("  Token   : ...{}", refTrade.getTokenId().length() > 10 ? refTrade.getTokenId().substring(0, 10) + "..."
                : refTrade.getTokenId());
        log.info("  Accion  : {} a {}c (original {}c + {}c tolerancia)", accion,
                String.format("%.1f", orderPrice),
                String.format("%.1f", originalPrice),
                String.format("%.0f", PRICE_TOLERANCE_CENTS));
        log.info("  Ellos   : ${} acumulado", String.format("%.0f", totalAccumulated));
        log.info("  Nosotros: +${} (total apostado: ${})", String.format("%.2f", increment), String.format("%.2f", targetBet));
        log.info("==================================================");
        log.info("");

        if (!config.isDryRun()) {
            submitOrderViaPython(refTrade, increment, orderPrice);
        }
    }

    private boolean passesFilters(DetectedTrade trade) {
        double price = trade.getPriceCents();
        if (price < config.getMinPriceCents())
            return false;
        if (price > config.getMaxPriceCents())
            return false;
        if (trade.getAmountUsdc() <= 0)
            return false;
        return true;
    }

    /**
     * Calcula cuanto deberiamos haber apostado EN TOTAL segun el acumulado de ellos.
     * Devuelve el TARGET_TOTALS del umbral mas alto cruzado.
     *   >= $500    -> $1 total
     *   >= $2.000  -> $2 total
     *   >= $5.000  -> $3 total
     *   >= $20.000 -> $4 total
     */
    private double calculateTargetBet(double theirTotalUsdc) {
        double target = 0;
        for (int i = 0; i < THRESHOLDS.length; i++) {
            if (theirTotalUsdc >= THRESHOLDS[i]) {
                target = TARGET_TOTALS[i];
            }
        }
        return target;
    }

    private int countThresholdsCrossed(double theirTotalUsdc) {
        int count = 0;
        for (double threshold : THRESHOLDS) {
            if (theirTotalUsdc >= threshold) count++;
        }
        return count;
    }

    private void submitOrderViaPython(DetectedTrade trade, double ourBetUsdc, double priceCents) {
        try {
            String side = trade.getSide() == DetectedTrade.Side.YES ? "BUY" : "SELL";
            String tokenId = trade.getTokenId();

            ProcessBuilder pb = new ProcessBuilder(
                    "python", PYTHON_SCRIPT,
                    tokenId,
                    side,
                    String.format(java.util.Locale.US, "%.1f", priceCents),
                    String.format(java.util.Locale.US, "%.2f", ourBetUsdc));
            // place_order.py debe estar en el directorio desde el que se ejecuta el jar
            // (o, en su defecto, en el cwd del proceso Java actual).
            pb.directory(new java.io.File(System.getProperty("user.dir")));
            pb.redirectErrorStream(true);

            log.info("Enviando orden via py_clob_client...");
            Process process = pb.start();

            StringBuilder output = new StringBuilder();
            try (BufferedReader reader = new BufferedReader(
                    new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    output.append(line);
                }
            }

            int exitCode = process.waitFor();
            String result = output.toString().trim();

            if (exitCode == 0 && result.contains("\"success\"")) {
                log.info("ORDEN EJECUTADA - Respuesta: {}", result);
            } else {
                log.error("Error ejecutando orden: {}", result);
            }

        } catch (Exception e) {
            log.error("Error llamando a place_order.py: {}", e.getMessage(), e);
        }
    }
}
