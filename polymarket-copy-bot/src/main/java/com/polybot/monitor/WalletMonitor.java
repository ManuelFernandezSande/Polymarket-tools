package com.polybot.monitor;

import com.polybot.config.BotConfig;
import com.polybot.executor.TradeExecutor;
import com.polybot.model.DetectedTrade;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.web3j.protocol.Web3j;
import org.web3j.protocol.core.DefaultBlockParameter;
import org.web3j.protocol.core.methods.request.EthFilter;
import org.web3j.protocol.core.methods.response.EthLog;
import org.web3j.protocol.core.methods.response.Log;
import org.web3j.protocol.http.HttpService;
import java.math.BigInteger;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Monitoriza los eventos OrderFilled de los tres exchanges de Polymarket en Polygon.
 *
 * En vez de filtrar por tx.getFrom() (que es el relayer, no el usuario), escuchamos
 * el evento OrderFilled, que lleva la wallet real del dueño de cada orden.
 *
 * Estructura del evento OrderFilled en V2 (comprobada con transacciones reales):
 *   topic[1] = orderHash (indexed)
 *   topic[2] = maker     (indexed) -> dueño de la orden que se ha llenado
 *   topic[3] = taker     (indexed) -> contraparte
 *   data[0]  = side      (0 = compra, 1 = venta) desde el punto de vista del maker
 *   data[1]  = tokenId   del outcome de esa orden
 *   data[2]  = makerAmountFilled (lo que entrega el maker: USDC si compra, acciones si vende)
 *   data[3]  = takerAmountFilled (lo que recibe el maker: acciones si compra, USDC si vende)
 *   data[4]  = fee
 *   ...
 *
 * Cada orden llenada emite su propio evento con su dueño como "maker", incluida la orden
 * del taker (en ese evento el campo taker es el propio exchange). Por eso basta con mirar
 * el campo maker: mirar tambien el campo taker contaria la misma operacion dos veces y,
 * ademas, en ese evento el token puede ser el del outcome contrario.
 *
 * Los exchanges V1 (anteriores a 2026-04-28) ya no emiten eventos y usaban otro formato,
 * asi que no se vigilan. Las ventas no se copian: el bot solo replica compras.
 */
public class WalletMonitor {

    private static final Logger log = LoggerFactory.getLogger(WalletMonitor.class);

    // Exchanges de Polymarket que emiten OrderFilled (lista oficial: docs.polymarket.com/resources/contracts).
    // Los tres usan el mismo evento y el mismo formato de datos (comprobado on-chain el 23-nov-2026).
    // Antes solo se vigilaba el primero y se perdian ~17% de las compras (mercados Neg Risk y ExchangeV3).
    static final List<String> EXCHANGES = Arrays.asList(
            "0xe111180000d2663c0091e4f400237545b87b996b",   // CTF Exchange
            "0xe2222d279d744050d28e00520010520000310f59",   // Neg Risk CTF Exchange (mercados de varios resultados)
            "0xe3333700ca9d93003f00f0f71f8515005f6c00aa");  // ExchangeV3 (Polymarket Protocol V2)

    // Topic del evento OrderFilled
    private static final String ORDER_FILLED_TOPIC_V2 =
            "0xd543adfd945773f1a62f74f0ee55a5e3b9b1a28262980ba90b1a89f2ea84d8ee";

    private static final BigInteger SIDE_BUY = BigInteger.ZERO;

    // Maximo de bloques por consulta eth_getLogs (los RPC limitan el rango)
    private static final BigInteger MAX_BLOCKS_PER_QUERY = BigInteger.valueOf(50);

    private final BotConfig        config;
    private final TradeExecutor    executor;
    private static final int POLL_INTERVAL_MS = 6000; // Consultar cada 6 segundos (~3 bloques)

    private volatile boolean       running = true;
    private final Web3j            web3j;
    private final ExecutorService  threadPool = Executors.newFixedThreadPool(10);

    public WalletMonitor(BotConfig config, TradeExecutor executor) {
        this.config   = config;
        this.executor = executor;
        this.web3j    = Web3j.build(new HttpService(config.getPolygonRpcUrl()));
    }

    public void start() throws Exception {
        log.info("Conectando a Polygon: {}", config.maskedRpcUrl());   // sin la clave del RPC
        log.info("Escuchando eventos OrderFilled para {} wallets objetivo...",
                config.getTargetWallets().size());
        // Obtener bloque actual como punto de partida
        BigInteger lastBlock = web3j.ethBlockNumber().send().getBlockNumber();
        log.info("Vigilando desde el bloque #{}", lastBlock);

        // Polling: cada 6s consultamos bloque actual + logs del rango nuevo.
        // Si el RPC falla en un rango, no avanzamos: se reintenta en la siguiente vuelta
        // para no perder operaciones.
        while (running) {
            try {
                BigInteger currentBlock = web3j.ethBlockNumber().send().getBlockNumber();

                if (currentBlock.compareTo(lastBlock) > 0) {
                    BigInteger from = lastBlock.add(BigInteger.ONE);
                    BigInteger to = currentBlock.min(from.add(MAX_BLOCKS_PER_QUERY).subtract(BigInteger.ONE));
                    if (processBlockRange(from, to)) {
                        lastBlock = to;
                    }
                }

                Thread.sleep(POLL_INTERVAL_MS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            } catch (Exception e) {
                log.warn("Error en polling, reintentando en 10s: {}", e.getMessage());
                Thread.sleep(10000);
            }
        }
    }

    public void stop() {
        running = false;
        threadPool.shutdown();
        web3j.shutdown();
    }

    /** Devuelve true si el rango se ha leido bien (aunque no tuviera eventos). */
    private boolean processBlockRange(BigInteger from, BigInteger to) {
        try {
            EthFilter filter = new EthFilter(
                    DefaultBlockParameter.valueOf(from),
                    DefaultBlockParameter.valueOf(to),
                    EXCHANGES
            );
            filter.addSingleTopic(ORDER_FILLED_TOPIC_V2);

            EthLog ethLog = web3j.ethGetLogs(filter).send();
            if (ethLog.hasError()) {
                log.debug("El RPC devolvio error en bloques {}-{} (se reintenta): {}", from, to, ethLog.getError().getMessage());
                return false;
            }
            List<EthLog.LogResult> logs = ethLog.getLogs();

            if (logs != null && !logs.isEmpty()) {
                log.debug("Encontrados {} eventos OrderFilled en bloques #{}-#{}", logs.size(), from, to);
                for (EthLog.LogResult logResult : logs) {
                    processOrderFilledEvent((Log) logResult.get());
                }
            }
            return true;
        } catch (Exception e) {
            log.warn("Error consultando logs bloques {}-{} (se reintenta): {}", from, to, e.getMessage());
            return false;
        }
    }

    private void processOrderFilledEvent(Log eventLog) {
        try {
            List<String> topics = eventLog.getTopics();
            if (topics == null || topics.size() < 4) return;

            // Convertir de bytes32 a address (quitar los 12 bytes de padding)
            String makerRaw = topics.get(2);
            String maker = "0x" + makerRaw.substring(makerRaw.length() - 40);
            String makerLower = maker.toLowerCase();

            boolean isTarget = config.getTargetWallets().stream()
                    .anyMatch(w -> w.trim().toLowerCase().equals(makerLower));
            if (!isTarget) return;

            DetectedTrade trade = parseOrderFilledEvent(eventLog, maker);
            if (trade != null) {
                log.info("Compra detectada | wallet ...{} | token {} | ${} a {}c | bloque #{}",
                        maker.substring(maker.length() - 8),
                        trade.getMarketId(),
                        String.format(java.util.Locale.US, "%.2f", trade.getAmountUsdc()),
                        String.format(java.util.Locale.US, "%.1f", trade.getPriceCents()),
                        eventLog.getBlockNumber());
                scheduleAndExecute(trade);
            }

        } catch (Exception e) {
            log.warn("Error procesando evento OrderFilled: {}", e.getMessage());
        }
    }

    private DetectedTrade parseOrderFilledEvent(Log eventLog, String targetWallet) {
        try {
            String data = eventLog.getData();
            if (data == null || data.length() < 2 + 4 * 64) return null;
            String hex = data.startsWith("0x") ? data.substring(2) : data;

            BigInteger side              = new BigInteger(hex.substring(0, 64), 16);
            BigInteger tokenIdNum        = new BigInteger(hex.substring(64, 128), 16);
            BigInteger makerAmountFilled = new BigInteger(hex.substring(128, 192), 16);
            BigInteger takerAmountFilled = new BigInteger(hex.substring(192, 256), 16);

            // Solo copiamos COMPRAS: el bot esta pensado para cuentas buy-and-hold.
            if (!side.equals(SIDE_BUY)) return null;

            // En una compra el maker entrega USDC (makerAmount) y recibe acciones (takerAmount).
            // Ambos con 6 decimales.
            String tokenId    = tokenIdNum.toString();
            double usdcAmount = makerAmountFilled.doubleValue() / 1_000_000.0;
            double shares     = takerAmountFilled.doubleValue() / 1_000_000.0;
            // Redondeo a 0.01c para que un 99.0 no salga 99.0000001 por coma flotante
            double priceCents = shares > 0 ? Math.round((usdcAmount / shares) * 10_000.0) / 100.0 : 50.0;

            return new DetectedTrade(
                    targetWallet,
                    "token:" + (tokenId.length() > 20 ? tokenId.substring(0, 20) + "..." : tokenId),
                    tokenId,
                    DetectedTrade.Side.YES, // solo compras; la logica de venta no esta implementada
                    priceCents,
                    usdcAmount,
                    eventLog.getTransactionHash(),
                    eventLog.getAddress()   // exchange de origen: las compras del V3 se copian por position_id
            );

        } catch (Exception e) {
            log.warn("Error decodificando evento: {}", e.getMessage());
            return null;
        }
    }

    private void scheduleAndExecute(DetectedTrade trade) {
        int delay = config.getCopyDelaySeconds();
        threadPool.submit(() -> {
            try {
                if (delay > 0) {
                    log.info("Esperando {}s antes de ejecutar...", delay);
                    Thread.sleep(delay * 1000L);
                }
                executor.execute(trade);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
    }
}
