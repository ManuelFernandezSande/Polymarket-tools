package com.polybot.executor;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.polybot.config.BotConfig;
import com.polybot.logger.TradeLogger;
import com.polybot.model.DetectedTrade;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.BufferedReader;
import java.io.File;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.Iterator;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Decide y ejecuta las compras que copian a las cuentas seguidas.
 *
 * - Cuanto comprar lo decide BudgetPlanner: nunca se pasa del tope por mercado, ni
 *   siquiera con el minimo de acciones por orden.
 * - Lo gastado (committed) solo aumenta con lo que se ha PAGADO de verdad (o, en modo
 *   prueba, con lo que se habria pagado). Si el envio falla, el tramo sigue abierto.
 * - Las ordenes son FAK (fill-and-kill): se llena lo que haya al precio limite y el resto
 *   se cancela. No quedan ordenes abiertas en el libro.
 * - El estado (acumulado de la cuenta seguida y lo gastado por mercado) se guarda en
 *   estado_copybot.json y se recupera al arrancar.
 */
public class TradeExecutor {

    private static final Logger log = LoggerFactory.getLogger(TradeExecutor.class);
    private static final String PYTHON_SCRIPT = "place_order.py";
    private static final double PRICE_TOLERANCE_CENTS = 1.0;   // pagar como mucho 1 centimo mas
    private static final double MIN_SHARES = 5.0;              // minimo por orden de Polymarket

    private final BotConfig config;
    private final TradeLogger tradeLogger;
    private final File stateFile;
    private final ObjectMapper json = new ObjectMapper();

    /** tokenId -> acumulado de las cuentas seguidas en ese token. */
    private final Map<String, Double> theirTotals = new ConcurrentHashMap<>();
    /** tokenId -> lo que hemos gastado de verdad en ese token. */
    private final Map<String, Double> committed = new ConcurrentHashMap<>();

    public TradeExecutor(BotConfig config) {
        this(config, new TradeLogger(), new File("estado_copybot.json"));
    }

    public TradeExecutor(BotConfig config, TradeLogger logger, File stateFile) {
        this.config = config;
        this.tradeLogger = logger;
        this.stateFile = stateFile;
        loadState();
        log.info(config.isDryRun()
                ? "Modo PRUEBA (DRY_RUN=true): no se envia ninguna orden"
                : "Modo REAL (DRY_RUN=false): se envian ordenes FAK via place_order.py");
    }

    // synchronized: varios fills pueden llegar a la vez y no queremos gastar dos veces el mismo tramo
    public synchronized void execute(DetectedTrade trade) {
        if (!passesFilters(trade)) {
            return;
        }
        String token = trade.getTokenId();
        double theirTotal = theirTotals.merge(token, trade.getAmountUsdc(), Double::sum);
        double spent = committed.getOrDefault(token, 0.0);

        double limitCents = Math.min(trade.getPriceCents() + PRICE_TOLERANCE_CENTS, config.getMaxPriceCents());
        double limitPrice = Math.round(limitCents) / 100.0;   // precios de 1 centimo
        BudgetPlanner.Plan plan = BudgetPlanner.plan(theirTotal, spent, limitPrice, MIN_SHARES);
        saveState();

        if (!plan.buy()) {
            if (BudgetPlanner.targetTotal(theirTotal) > spent) {   // solo interesa si habia tramo por cubrir
                log.info("Compra omitida en ...{}: {}", tail(token), plan.skipReason);
                tradeLogger.log(trade, theirTotal, BudgetPlanner.targetTotal(theirTotal), limitPrice,
                        0, "OMITIDA: " + plan.skipReason, 0, 0, "");
            }
            return;
        }

        log.info("");
        log.info("==================================================");
        log.info(config.isDryRun() ? "  COMPRA [SIMULACION]" : "  COMPRA REAL (tramo {}/{})",
                BudgetPlanner.thresholdsCrossed(theirTotal), BudgetPlanner.THRESHOLDS.length);
        log.info("  Wallet seguida : ...{}", tail(trade.getSourceWallet()));
        log.info("  Token          : ...{}", tail(token));
        log.info("  Precio visto   : {}c  -> limite {}c", fmt1(trade.getPriceCents()), fmt1(limitCents));
        log.info("  Ellos          : {} $ acumulados en este token", fmt0(theirTotal));
        log.info("  Nosotros       : {} $ ahora (llevabamos {} $, tope del tramo {} $)",
                fmt2(plan.amountUsdc), fmt2(spent), fmt2(BudgetPlanner.targetTotal(theirTotal)));
        log.info("==================================================");

        if (config.isDryRun()) {
            committed.merge(token, plan.amountUsdc, Double::sum);
            saveState();
            tradeLogger.log(trade, theirTotal, BudgetPlanner.targetTotal(theirTotal), limitPrice,
                    plan.amountUsdc, "SIMULADA", plan.shares, plan.amountUsdc, "");
            return;
        }

        OrderResult r = submitOrderViaPython(token, limitPrice, plan.amountUsdc);
        if (r.paidUsdc > 0) {
            committed.merge(token, r.paidUsdc, Double::sum);
            saveState();
        }
        tradeLogger.log(trade, theirTotal, BudgetPlanner.targetTotal(theirTotal), limitPrice,
                plan.amountUsdc, r.status, r.filledShares, r.paidUsdc, r.orderId);
        switch (r.status) {
            case "LLENADA":
                log.info("ORDEN LLENADA: {} acciones por {} $ (id {})", fmt2(r.filledShares), fmt2(r.paidUsdc), r.orderId);
                break;
            case "PARCIAL":
                log.info("ORDEN LLENADA EN PARTE: {} acciones por {} $ de {} $ (id {}); el resto se cancelo",
                        fmt2(r.filledShares), fmt2(r.paidUsdc), fmt2(plan.amountUsdc), r.orderId);
                break;
            case "SIN_CONTRAPARTIDA":
                log.info("ORDEN NO LLENADA: no habia ventas a {}c o menos; se cancelo sin gastar nada", fmt1(limitCents));
                break;
            default:
                log.error("ERROR al enviar la orden ({}): {}", r.status, r.error);
        }
    }

    private boolean passesFilters(DetectedTrade trade) {
        double price = trade.getPriceCents();
        return price >= config.getMinPriceCents() && price <= config.getMaxPriceCents() && trade.getAmountUsdc() > 0;
    }

    // ---------------------------------------------------------------- envio
    static final class OrderResult {
        String status = "ERROR";
        String orderId = "";
        String error = "";
        double filledShares = 0;
        double paidUsdc = 0;
    }

    /** Llama a place_order.py y lee su respuesta JSON (una linea). */
    private OrderResult submitOrderViaPython(String tokenId, double limitPrice, double amountUsdc) {
        OrderResult r = new OrderResult();
        try {
            ProcessBuilder pb = new ProcessBuilder(
                    pythonCommand(), PYTHON_SCRIPT, tokenId, "BUY",
                    String.format(java.util.Locale.US, "%.2f", limitPrice),
                    String.format(java.util.Locale.US, "%.2f", amountUsdc));
            pb.directory(new File(System.getProperty("user.dir")));
            pb.redirectErrorStream(true);
            Process process = pb.start();
            StringBuilder out = new StringBuilder();
            try (BufferedReader reader = new BufferedReader(
                    new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    out.append(line).append('\n');
                }
            }
            process.waitFor();
            String lastLine = lastNonEmptyLine(out.toString());
            JsonNode node = json.readTree(lastLine);
            r.status = node.path("status").asText("ERROR");
            r.orderId = node.path("order_id").asText("");
            r.filledShares = node.path("filled_shares").asDouble(0);
            r.paidUsdc = node.path("paid_usdc").asDouble(0);
            r.error = node.path("error").asText("");
        } catch (Exception e) {
            r.status = "ERROR";
            r.error = e.getMessage();
        }
        return r;
    }

    private static String pythonCommand() {
        String p = System.getenv("PYTHON");
        return (p != null && !p.isBlank()) ? p : "python";
    }

    private static String lastNonEmptyLine(String s) {
        String[] lines = s.trim().split("\n");
        return lines.length == 0 ? "{}" : lines[lines.length - 1].trim();
    }

    // ---------------------------------------------------------------- estado
    private void loadState() {
        if (!stateFile.exists()) {
            return;
        }
        try {
            JsonNode root = json.readTree(stateFile);
            for (Iterator<Map.Entry<String, JsonNode>> it = root.fields(); it.hasNext(); ) {
                Map.Entry<String, JsonNode> e = it.next();
                theirTotals.put(e.getKey(), e.getValue().path("their_total").asDouble(0));
                committed.put(e.getKey(), e.getValue().path("committed").asDouble(0));
            }
            log.info("Estado recuperado de {}: {} mercados", stateFile.getName(), theirTotals.size());
        } catch (Exception e) {
            throw new IllegalStateException("No se pudo leer " + stateFile + ": " + e.getMessage()
                    + ". Corrigelo o borralo a mano (se perderia lo acumulado).", e);
        }
    }

    private void saveState() {
        try {
            ObjectNode root = json.createObjectNode();
            for (String token : theirTotals.keySet()) {
                ObjectNode n = root.putObject(token);
                n.put("their_total", theirTotals.getOrDefault(token, 0.0));
                n.put("committed", committed.getOrDefault(token, 0.0));
            }
            File tmp = new File(stateFile.getPath() + ".tmp");
            json.writerWithDefaultPrettyPrinter().writeValue(tmp, root);
            Files.move(tmp.toPath(), stateFile.toPath(), StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE);
        } catch (Exception e) {
            log.error("No se pudo guardar el estado en {}: {}", stateFile, e.getMessage());
        }
    }

    /** Para los tests: lo gastado en un token. */
    double committedFor(String token) {
        return committed.getOrDefault(token, 0.0);
    }

    // ---------------------------------------------------------------- formato
    private static String tail(String s) {
        return s == null ? "?" : (s.length() > 8 ? s.substring(s.length() - 8) : s);
    }

    private static String fmt0(double x) { return String.format(java.util.Locale.US, "%.0f", x); }
    private static String fmt1(double x) { return String.format(java.util.Locale.US, "%.1f", x); }
    private static String fmt2(double x) { return String.format(java.util.Locale.US, "%.2f", x); }
}
