package com.polybot.monitor;

import com.polybot.config.BotConfig;
import com.polybot.executor.TradeExecutor;
import com.polybot.model.DetectedTrade;
import com.polybot.parser.PolymarketParser;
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
 * Monitoriza eventos OrderFilled del contrato CTF Exchange de Polymarket.
 *
 * CAMBIO CLAVE: En vez de filtrar por tx.getFrom() (que era el relayer, no el usuario),
 * ahora escuchamos el evento OrderFilled que contiene el campo 'maker' = wallet real del usuario.
 *
 * Estructura del evento OrderFilled:
 *   event OrderFilled(
 *     bytes32 indexed orderHash,   <- topic[1]
 *     address indexed maker,       <- topic[2] ← AQUI está la wallet del usuario
 *     address indexed taker,       <- topic[3]
 *     uint256 makerAssetId,        <- data[0]
 *     uint256 takerAssetId,        <- data[1]
 *     uint256 makerAmountFilled,   <- data[2]
 *     uint256 takerAmountFilled,   <- data[3]
 *     uint256 fee                  <- data[4]
 *   )
 */
public class WalletMonitor {

    private static final Logger log = LoggerFactory.getLogger(WalletMonitor.class);

    // Contratos de Polymarket en Polygon
    private static final String CTF_EXCHANGE      = "0x4bFb41d5B3570DeFd03C39a9A4D8dE6Bd8B8982E";
    private static final String NEG_RISK_EXCHANGE = "0xC5d563A36AE78145C45a50134d48A1215220f80a";

    // Topic del evento OrderFilled = keccak256("OrderFilled(bytes32,address,address,uint256,uint256,uint256,uint256,uint256)")
    private static final String ORDER_FILLED_TOPIC =
            "0xd0a08e8c493f9c94f29311604c9de1b4e8c8d4c06c0d1d3d0f1d0c0b0a09080";

    // Topic correcto del evento OrderFilled (calculado del ABI real)
    private static final String ORDER_FILLED_TOPIC_REAL =
            "0xd0a08e8c493f9c94f29311604c9de1b4e8c8d4c06bd0c789af57f2d65bfec0f6";

    private final BotConfig        config;
    private final PolymarketParser parser;
    private final TradeExecutor    executor;
    private static final int POLL_INTERVAL_MS = 6000; // Consultar cada 6 segundos (~3 bloques)

    private volatile boolean       running = true;
    private final Web3j            web3j;
    private final ExecutorService  threadPool = Executors.newFixedThreadPool(10);

    public WalletMonitor(BotConfig config, PolymarketParser parser, TradeExecutor executor) {
        this.config   = config;
        this.parser   = parser;
        this.executor = executor;
        this.web3j    = Web3j.build(new HttpService(config.getPolygonRpcUrl()));
    }

    public void start() throws Exception {
        log.info("Conectando a Polygon: {}", config.getPolygonRpcUrl());
        log.info("Escuchando eventos OrderFilled para {} wallets objetivo...",
                config.getTargetWallets().size());
        // Obtener bloque actual como punto de partida
        BigInteger lastBlock = web3j.ethBlockNumber().send().getBlockNumber();

        // Polling: cada 6s consultamos bloque actual + logs del rango nuevo
        // ~3 llamadas por ciclo (1 ethBlockNumber + 2 ethGetLogs) = ~43K/dia vs ~130K antes
        while (running) {
            try {
                BigInteger currentBlock = web3j.ethBlockNumber().send().getBlockNumber();

                if (currentBlock.compareTo(lastBlock) > 0) {
                    BigInteger from = lastBlock.add(BigInteger.ONE);
                    processBlockRange(from, currentBlock);
                    lastBlock = currentBlock;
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

    private void processBlockRange(BigInteger from, BigInteger to) {
        for (String contract : Arrays.asList(CTF_EXCHANGE, NEG_RISK_EXCHANGE)) {
            try {
                EthFilter filter = new EthFilter(
                        DefaultBlockParameter.valueOf(from),
                        DefaultBlockParameter.valueOf(to),
                        contract
                );
                filter.addSingleTopic(ORDER_FILLED_TOPIC_REAL);

                EthLog ethLog = web3j.ethGetLogs(filter).send();
                List<EthLog.LogResult> logs = ethLog.getLogs();

                if (logs != null && !logs.isEmpty()) {
                    log.debug("Encontrados {} eventos OrderFilled en bloques #{}-#{}", logs.size(), from, to);
                    for (EthLog.LogResult logResult : logs) {
                        processOrderFilledEvent((Log) logResult.get(), contract);
                    }
                }
            } catch (Exception e) {
                log.debug("Error consultando logs bloques {}-{}: {}", from, to, e.getMessage());
            }
        }
    }

    private void processOrderFilledEvent(Log eventLog, String contract) {
        try {
            List<String> topics = eventLog.getTopics();
            if (topics == null || topics.size() < 3) return;

            // topic[0] = hash del evento
            // topic[1] = orderHash (indexed)
            // topic[2] = maker (indexed) ← wallet real del usuario que apostó
            // topic[3] = taker (indexed)

            String makerRaw = topics.get(2);
            // Convertir de bytes32 a address (quitar los 12 bytes de padding)
            String maker = "0x" + makerRaw.substring(makerRaw.length() - 40);

            // Comprobar si el maker es una de nuestras wallets objetivo
            String makerLower = maker.toLowerCase();
            boolean isTarget = config.getTargetWallets().stream()
                    .anyMatch(w -> w.toLowerCase().equals(makerLower));

            if (!isTarget) return;

            // Parsear el evento para extraer detalles
            DetectedTrade trade = parseOrderFilledEvent(eventLog, maker, contract);
            if (trade != null) {
                scheduleAndExecute(trade);
            }

        } catch (Exception e) {
            log.warn("Error procesando evento OrderFilled: {}", e.getMessage());
        }
    }

    private DetectedTrade parseOrderFilledEvent(Log eventLog, String maker, String contract) {
        try {
            // Decodificar el campo data del evento
            // data contiene (sin padding de 32 bytes cada uno):
            // [0] makerAssetId  (uint256) = tokenId del activo del maker
            // [1] takerAssetId  (uint256) = tokenId del activo del taker
            // [2] makerAmountFilled (uint256)
            // [3] takerAmountFilled (uint256)
            // [4] fee (uint256)

            String data = eventLog.getData();
            log.debug("Datos del evento (longitud {}): {}", data != null ? data.length() : 0, data);
            if (data == null || data.length() < 2 + 5 * 64) return null;

            // Eliminar "0x"
            String hex = data.startsWith("0x") ? data.substring(2) : data;

            BigInteger makerAssetId      = new BigInteger(hex.substring(0, 64), 16);
            BigInteger takerAssetId      = new BigInteger(hex.substring(64, 128), 16);
            BigInteger makerAmountFilled = new BigInteger(hex.substring(128, 192), 16);
            BigInteger takerAmountFilled = new BigInteger(hex.substring(192, 256), 16);

            // Si makerAssetId == 0, el maker paga USDC y recibe acciones (COMPRA)
            // Si takerAssetId == 0, el maker recibe USDC y entrega acciones (VENTA)
            boolean makerIsBuyer = makerAssetId.equals(BigInteger.ZERO);

            String tokenId;
            double usdcAmount;
            double priceCents;

            if (makerIsBuyer) {
                // Maker compra: paga USDC (makerAmount), recibe acciones (takerAmount)
                tokenId   = takerAssetId.toString();
                usdcAmount = makerAmountFilled.doubleValue() / 1_000_000.0;
                double shares = takerAmountFilled.doubleValue() / 1_000_000.0;
                priceCents = shares > 0 ? (usdcAmount / shares) * 100.0 : 50.0;
            } else {
                // Maker vende: entrega acciones (makerAmount), recibe USDC (takerAmount)
                tokenId   = makerAssetId.toString();
                usdcAmount = takerAmountFilled.doubleValue() / 1_000_000.0;
                double shares = makerAmountFilled.doubleValue() / 1_000_000.0;
                priceCents = shares > 0 ? (usdcAmount / shares) * 100.0 : 50.0;
            }

            // COMPRA = makerIsBuyer, VENTA = !makerIsBuyer
            // Usamos YES para COMPRA y NO para VENTA hasta tener API del mercado
            DetectedTrade.Side side = makerIsBuyer ? DetectedTrade.Side.YES : DetectedTrade.Side.NO;

            return new DetectedTrade(
                    maker,
                    "token:" + (tokenId.length() > 20 ? tokenId.substring(0, 20) + "..." : tokenId),
                    tokenId,
                    side,
                    priceCents,
                    usdcAmount,
                    eventLog.getTransactionHash()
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
