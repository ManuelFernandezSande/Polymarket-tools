package com.polybot.executor;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.polybot.config.BotConfig;
import com.polybot.logger.TradeLogger;
import com.polybot.model.DetectedTrade;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Decide y ejecuta las compras que copian a las cuentas seguidas.
 *
 * Presupuesto POR MERCADO (el "Si" y el "No" de un mercado comparten los 4 $, sumando
 * todas las cuentas seguidas):
 *   disponible = tope del tramo - gastado - reservado en ordenes pendientes
 * - gastado: lo PAGADO de verdad (o, en simulacion, lo que se habria pagado).
 * - reservado: el importe entero de cada orden aceptada cuyo resultado aun no se conoce
 *   (estado PENDIENTE) o que no se pudo confirmar (DESCONOCIDO). Antes de cada decision se
 *   consulta el estado de las pendientes; al cerrarse, se suma lo pagado y se libera el resto.
 *   Las DESCONOCIDAS no tienen forma de consultarse: siguen reservadas hasta revisarlas a
 *   mano en el archivo de estado.
 *
 * Simulacion y modo real usan archivos distintos (estado y CSV), para que practicar en
 * simulacion no consuma los tramos del modo real.
 */
public class TradeExecutor {

    private static final Logger log = LoggerFactory.getLogger(TradeExecutor.class);
    private static final double PRICE_TOLERANCE_CENTS = 1.0;   // pagar como mucho 1 centimo mas
    private static final double MIN_SHARES = 5.0;              // minimo por orden habitual de Polymarket
    private static final int STATE_FORMAT = 2;                 // 2: presupuesto por mercado + reservas

    private final BotConfig config;
    private final TradeLogger tradeLogger;
    private final File stateFile;
    private final OrderGateway gateway;
    private final MarketResolver resolver;
    private final ObjectMapper json = new ObjectMapper();

    /** mercado -> acumulado de las cuentas seguidas (sumando Si y No). */
    private final Map<String, Double> theirTotals = new ConcurrentHashMap<>();
    /** mercado -> gastado de verdad. */
    private final Map<String, Double> spent = new ConcurrentHashMap<>();
    /** ordenes con resultado aun no conocido. */
    private final List<Pending> pending = new ArrayList<>();

    static final class Pending {   // status: ENVIANDO (solo en memoria/disco durante el envio), PENDIENTE o DESCONOCIDO
        String orderId;
        String market;
        String token;
        double amount;
        String status;   // PENDIENTE o DESCONOCIDO
    }

    /** Nombres de los archivos segun el modo. */
    public static String stateFileName(boolean dryRun) {
        return dryRun ? "estado_copybot_simulacion.json" : "estado_copybot.json";
    }

    public static String csvFileName(boolean dryRun) {
        return dryRun ? "trades_log_simulacion.csv" : "trades_log.csv";
    }

    public TradeExecutor(BotConfig config) {
        this(config, new TradeLogger(new File(csvFileName(config.isDryRun()))),
                new File(stateFileName(config.isDryRun())), new OrderGateway.Python(), new MarketResolver.DataApi());
    }

    public TradeExecutor(BotConfig config, TradeLogger logger, File stateFile, OrderGateway gateway,
                         MarketResolver resolver) {
        this.config = config;
        this.tradeLogger = logger;
        this.stateFile = stateFile;
        this.gateway = gateway;
        this.resolver = resolver;
        loadState();
        log.info(config.isDryRun()
                ? "Modo PRUEBA (DRY_RUN=true): no se envia ninguna orden. Estado en {}"
                : "Modo REAL (DRY_RUN=false): ordenes FAK via place_order.py. Estado en {}", stateFile.getName());
        if (pending.stream().anyMatch(p -> p.status.equals("DESCONOCIDO"))) {
            log.warn("Hay ordenes DESCONOCIDAS reservando presupuesto en {}: revisalas a mano en Polymarket",
                    stateFile.getName());
        }
    }

    // synchronized: varios fills pueden llegar a la vez y no queremos gastar dos veces el mismo tramo
    public synchronized void execute(DetectedTrade trade) {
        if (!passesFilters(trade)) {
            return;
        }
        String token = trade.getTokenId();
        String market = resolver.marketOf(token);
        if (market == null) {
            log.warn("Compra omitida en ...{}: no se pudo saber a que mercado pertenece el token", tail(token));
            tradeLogger.log(trade, "", 0, 0, 0, 0, "OMITIDA: mercado desconocido", 0, 0, "");
            return;
        }
        refreshPending();

        double theirTotal = theirTotals.merge(market, trade.getAmountUsdc(), Double::sum);
        double alreadySpent = spent.getOrDefault(market, 0.0);
        double reserved = reservedFor(market);
        double tier = BudgetPlanner.targetTotal(theirTotal);
        double limitCents = Math.min(trade.getPriceCents() + PRICE_TOLERANCE_CENTS, config.getMaxPriceCents());
        double limitPrice = Math.round(limitCents) / 100.0;   // precios de 1 centimo
        BudgetPlanner.Plan plan = BudgetPlanner.plan(theirTotal, alreadySpent + reserved, limitPrice, MIN_SHARES);
        saveState();

        if (!plan.buy()) {
            if (tier > alreadySpent + reserved) {   // solo interesa si habia tramo por cubrir
                log.info("Compra omitida en mercado ...{}: {}", tail(market), plan.skipReason);
                tradeLogger.log(trade, market, theirTotal, tier, limitPrice, 0, "OMITIDA: " + plan.skipReason, 0, 0, "");
            }
            return;
        }

        log.info("");
        log.info("==================================================");
        log.info(config.isDryRun() ? "  COMPRA [SIMULACION]" : "  COMPRA REAL (tramo {}/{})",
                BudgetPlanner.thresholdsCrossed(theirTotal), BudgetPlanner.THRESHOLDS.length);
        log.info("  Wallet seguida : ...{}", tail(trade.getSourceWallet()));
        log.info("  Mercado        : ...{}  (token ...{}{})", tail(market), tail(token), trade.isExchangeV3() ? ", ExchangeV3" : "");
        log.info("  Precio visto   : {}c  -> limite {}c", fmt1(trade.getPriceCents()), fmt1(limitCents));
        log.info("  Ellos          : {} $ acumulados en este mercado", fmt0(theirTotal));
        log.info("  Nosotros       : {} $ ahora (gastado {} $, reservado {} $, tope del tramo {} $)",
                fmt2(plan.amountUsdc), fmt2(alreadySpent), fmt2(reserved), fmt2(tier));
        log.info("==================================================");

        if (config.isDryRun()) {
            spent.merge(market, plan.amountUsdc, Double::sum);
            saveState();
            tradeLogger.log(trade, market, theirTotal, tier, limitPrice, plan.amountUsdc, "SIMULADA",
                    plan.shares, plan.amountUsdc, "");
            return;
        }

        // La reserva se guarda en disco ANTES de enviar: si el proceso muere entre el envio
        // y la respuesta, al arrancar queda como DESCONOCIDO y no se reutiliza ese dinero.
        Pending p = new Pending();
        p.orderId = "";
        p.market = market;
        p.token = token;
        p.amount = plan.amountUsdc;
        p.status = "ENVIANDO";
        pending.add(p);
        if (!saveState()) {
            pending.remove(p);
            log.error("Compra NO enviada: no se pudo guardar la reserva en {}", stateFile);
            tradeLogger.log(trade, market, theirTotal, tier, limitPrice, plan.amountUsdc,
                    "OMITIDA: no se pudo guardar el estado", 0, 0, "");
            return;
        }

        OrderGateway.Result r = gateway.buy(token, limitPrice, plan.amountUsdc, trade.isExchangeV3());
        if (r.isFinal()) {
            pending.remove(p);
            if (r.paidUsdc > 0) spent.merge(market, r.paidUsdc, Double::sum);
        } else {   // PENDIENTE (con id) o DESCONOCIDO: el importe entero sigue reservado
            p.orderId = r.orderId == null ? "" : r.orderId;
            p.status = r.status.equals("PENDIENTE") && !p.orderId.isEmpty() ? "PENDIENTE" : "DESCONOCIDO";
        }
        if (!saveState()) {
            log.error("No se pudo guardar el resultado de la orden en {}: revisa el estado a mano", stateFile);
        }
        tradeLogger.log(trade, market, theirTotal, tier, limitPrice, plan.amountUsdc, r.status,
                r.filledShares, r.paidUsdc, r.orderId);
        switch (r.status) {
            case "LLENADA":
                log.info("ORDEN LLENADA: {} acciones por {} $ (id {})", fmt2(r.filledShares), fmt2(r.paidUsdc), r.orderId);
                break;
            case "PARCIAL":
                log.info("ORDEN LLENADA EN PARTE: {} $ de {} $ (id {}); el resto se cancelo",
                        fmt2(r.paidUsdc), fmt2(plan.amountUsdc), r.orderId);
                break;
            case "SIN_CONTRAPARTIDA":
            case "CANCELADA":
                log.info("ORDEN NO LLENADA: nadie vendia a {}c o menos; no se gasto nada", fmt1(limitCents));
                break;
            case "PENDIENTE":
                log.info("ORDEN ACEPTADA, RESULTADO PENDIENTE (id {}): {} $ reservados hasta saber cuanto se lleno",
                        r.orderId, fmt2(plan.amountUsdc));
                break;
            case "DESCONOCIDO":
                log.warn("RESULTADO DESCONOCIDO ({}): {} $ quedan reservados. Revisa la orden en Polymarket", r.error,
                        fmt2(plan.amountUsdc));
                break;
            default:
                log.error("ERROR al enviar la orden: {}", r.error);
        }
    }

    /** Consulta las ordenes pendientes; las que han terminado pasan su pago a gastado. */
    private void refreshPending() {
        boolean changed = false;
        for (Iterator<Pending> it = pending.iterator(); it.hasNext(); ) {
            Pending p = it.next();
            if (!p.status.equals("PENDIENTE") || p.orderId == null || p.orderId.isEmpty()) continue;
            OrderGateway.Result r = gateway.status(p.orderId);
            if (r.isFinal() && !r.status.equals("ERROR")) {
                if (r.paidUsdc > 0) spent.merge(p.market, Math.min(r.paidUsdc, p.amount), Double::sum);
                log.info("Orden {} terminada ({}): {} $ gastados, {} $ liberados", p.orderId, r.status,
                        fmt2(Math.min(r.paidUsdc, p.amount)), fmt2(p.amount - Math.min(r.paidUsdc, p.amount)));
                it.remove();
                changed = true;
            }
        }
        if (changed) saveState();
    }

    private double reservedFor(String market) {
        return pending.stream().filter(p -> p.market.equals(market)).mapToDouble(p -> p.amount).sum();
    }

    private boolean passesFilters(DetectedTrade trade) {
        double price = trade.getPriceCents();
        return price >= config.getMinPriceCents() && price <= config.getMaxPriceCents() && trade.getAmountUsdc() > 0;
    }

    // ---------------------------------------------------------------- estado
    private void loadState() {
        if (!stateFile.exists()) {
            return;
        }
        try {
            JsonNode root = json.readTree(stateFile);
            if (root == null || root.path("formato").asInt(0) != STATE_FORMAT) {
                throw new IllegalStateException("formato antiguo o desconocido (la version anterior contaba el "
                        + "presupuesto por token, no por mercado). Revisa en Polymarket lo gastado, apartalo "
                        + "(renombralo) y vuelve a arrancar: el bot empezara de cero");
            }
            JsonNode markets = root.path("markets");
            for (Iterator<Map.Entry<String, JsonNode>> it = markets.fields(); it.hasNext(); ) {
                Map.Entry<String, JsonNode> e = it.next();
                theirTotals.put(e.getKey(), e.getValue().path("their_total").asDouble(0));
                spent.put(e.getKey(), e.getValue().path("spent").asDouble(0));
            }
            for (JsonNode n : root.path("pending")) {
                Pending p = new Pending();
                p.orderId = n.path("order_id").asText("");
                p.market = n.path("market").asText("");
                p.token = n.path("token").asText("");
                p.amount = n.path("amount").asDouble(0);
                p.status = n.path("status").asText("DESCONOCIDO");
                if (!p.status.equals("PENDIENTE")) p.status = "DESCONOCIDO";   // p. ej. murio ENVIANDO
                pending.add(p);
            }
            log.info("Estado recuperado de {}: {} mercados, {} ordenes sin resultado", stateFile.getName(),
                    theirTotals.size(), pending.size());
        } catch (Exception e) {
            throw new IllegalStateException("No se pudo leer " + stateFile + ": " + e.getMessage()
                    + ". Corrigelo o borralo a mano (se perderia lo acumulado).", e);
        }
    }

    /** Guarda el estado de forma atomica. Devuelve false si no se pudo. */
    private boolean saveState() {
        try {
            ObjectNode root = json.createObjectNode();
            root.put("formato", STATE_FORMAT);
            ObjectNode markets = root.putObject("markets");
            for (String m : theirTotals.keySet()) {
                ObjectNode n = markets.putObject(m);
                n.put("their_total", theirTotals.getOrDefault(m, 0.0));
                n.put("spent", spent.getOrDefault(m, 0.0));
            }
            ArrayNode arr = root.putArray("pending");
            for (Pending p : pending) {
                ObjectNode n = arr.addObject();
                n.put("order_id", p.orderId);
                n.put("market", p.market);
                n.put("token", p.token);
                n.put("amount", p.amount);
                n.put("status", p.status);
            }
            File tmp = new File(stateFile.getPath() + ".tmp");
            json.writerWithDefaultPrettyPrinter().writeValue(tmp, root);
            Files.move(tmp.toPath(), stateFile.toPath(), StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE);
            return true;
        } catch (Exception e) {
            log.error("No se pudo guardar el estado en {}: {}", stateFile, e.getMessage());
            return false;
        }
    }

    // ---------------------------------------------------------------- para los tests
    double spentFor(String market) {
        return spent.getOrDefault(market, 0.0);
    }

    double reservedForMarket(String market) {
        return reservedFor(market);
    }

    // ---------------------------------------------------------------- formato
    private static String tail(String s) {
        return s == null ? "?" : (s.length() > 8 ? s.substring(s.length() - 8) : s);
    }

    private static String fmt0(double x) { return String.format(Locale.US, "%.0f", x); }
    private static String fmt1(double x) { return String.format(Locale.US, "%.1f", x); }
    private static String fmt2(double x) { return String.format(Locale.US, "%.2f", x); }
}
