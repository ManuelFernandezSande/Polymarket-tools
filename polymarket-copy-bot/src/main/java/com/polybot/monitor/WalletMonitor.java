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
 * Monitoriza eventos OrderFilled de los exchanges de Polymarket en Polygon.
 *
 * En vez de filtrar por tx.getFrom() (que es el relayer, no el usuario), escuchamos
 * el evento OrderFilled, que lleva las wallets reales de maker y taker como topics.
 *
 * Estructura del evento OrderFilled:
 *   topic[1] = orderHash (indexed)
 *   topic[2] = maker     (indexed)
 *   topic[3] = taker     (indexed)
 *   data[0]  = makerAssetId
 *   data[1]  = takerAssetId
 *   data[2]  = makerAmountFilled
 *   data[3]  = takerAmountFilled
 *   ...
 * assetId == 0 significa USDC (colateral); cualquier otro valor es el token de un outcome.
 *
 * La wallet que copiamos puede aparecer como maker o como taker (una compra que cruza
 * el libro suele aparecer como taker), asi que se comprueban los dos lados.
 */
public class WalletMonitor {

    private static final Logger log = LoggerFactory.getLogger(WalletMonitor.class);

    // Contratos de Polymarket en Polygon que emiten OrderFilled.
    // EXCHANGE_V2: exchange vigente desde la migracion a CLOB V2 (2026-04-28).
    // Los otros dos son los exchanges V1; se mantienen por compatibilidad (inocuo si ya no emiten).
    private static final String EXCHANGE_V2       = "0xe111180000d2663c0091e4f400237545b87b996b";
    private static final String CTF_EXCHANGE      = "0x4bFb41d5B3570DeFd03C39a9A4D8dE6Bd8B8982E";
    private static final String NEG_RISK_EXCHANGE = "0xC5d563A36AE78145C45a50134d48A1215220f80a";

    // Topic del evento OrderFilled del exchange V2 (verificado con transacciones reales).
    private static final String ORDER_FILLED_TOPIC_V2 =
            "0xd543adfd945773f1a62f74f0ee55a5e3b9b1a28262980ba90b1a89f2ea84d8ee";
    // Topic del evento OrderFilled de los exchanges V1 =
    // keccak256("OrderFilled(bytes32,address,address,uint256,uint256,uint256,uint256,uint256)")
    private static final String ORDER_FILLED_TOPIC_V1 =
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
        for (String contract : Arrays.asList(EXCHANGE_V2, CTF_EXCHANGE, NEG_RISK_EXCHANGE)) {
            String topic = EXCHANGE_V2.equals(contract) ? ORDER_FILLED_TOPIC_V2 : ORDER_FILLED_TOPIC_V1;
            try {
                EthFilter filter = new EthFilter(
                        DefaultBlockParameter.valueOf(from),
                        DefaultBlockParameter.valueOf(to),
                        contract
                );
                filter.addSingleTopic(topic);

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
            if (topics == null || topics.size() < 4) return;

            // Convertir de bytes32 a address (quitar los 12 bytes de padding)
            String makerRaw = topics.get(2);
            String takerRaw = topics.get(3);
            String maker = "0x" + makerRaw.substring(makerRaw.length() - 40);
            String taker = "0x" + takerRaw.substring(takerRaw.length() - 40);
            String makerLower = maker.toLowerCase();
            String takerLower = taker.toLowerCase();

            boolean targetIsMaker = config.getTargetWallets().stream()
                    .anyMatch(w -> w.toLowerCase().equals(makerLower));
            boolean targetIsTaker = config.getTargetWallets().stream()
                    .anyMatch(w -> w.toLowerCase().equals(takerLower));

            if (!targetIsMaker && !targetIsTaker) return;

            String targetWallet = targetIsMaker ? maker : taker;

            // Parsear desde el punto de vista de la wallet objetivo (maker o taker)
            DetectedTrade trade = parseOrderFilledEvent(eventLog, targetWallet, targetIsMaker);
            if (trade != null) {
                scheduleAndExecute(trade);
            }

        } catch (Exception e) {
            log.warn("Error procesando evento OrderFilled: {}", e.getMessage());
        }
    }

    private DetectedTrade parseOrderFilledEvent(Log eventLog, String targetWallet, boolean targetIsMaker) {
        try {
            String data = eventLog.getData();
            if (data == null || data.length() < 2 + 4 * 64) return null;
            String hex = data.startsWith("0x") ? data.substring(2) : data;

            BigInteger makerAssetId      = new BigInteger(hex.substring(0, 64), 16);
            BigInteger takerAssetId      = new BigInteger(hex.substring(64, 128), 16);
            BigInteger makerAmountFilled = new BigInteger(hex.substring(128, 192), 16);
            BigInteger takerAmountFilled = new BigInteger(hex.substring(192, 256), 16);

            // ¿La wallet objetivo COMPRA un outcome pagando USDC?
            //  - si es maker: compra cuando makerAssetId == 0 (entrega USDC)
            //  - si es taker: compra cuando takerAssetId == 0 (entrega USDC)
            boolean targetBuys = targetIsMaker
                    ? makerAssetId.equals(BigInteger.ZERO)
                    : takerAssetId.equals(BigInteger.ZERO);

            // Solo copiamos COMPRAS: el bot esta pensado para cuentas buy-and-hold.
            // Las ventas se ignoran (en mercados NegRisk ademas aparecen patas de venta
            // que son artefactos de conversion, no una decision de la cuenta).
            if (!targetBuys) return null;

            String tokenId;
            double usdcAmount;
            double shares;
            if (targetIsMaker) {
                // maker entrega USDC (makerAmount) y recibe el token (takerAsset/takerAmount)
                tokenId    = takerAssetId.toString();
                usdcAmount = makerAmountFilled.doubleValue() / 1_000_000.0;
                shares     = takerAmountFilled.doubleValue() / 1_000_000.0;
            } else {
                // taker entrega USDC (takerAmount) y recibe el token (makerAsset/makerAmount)
                tokenId    = makerAssetId.toString();
                usdcAmount = takerAmountFilled.doubleValue() / 1_000_000.0;
                shares     = makerAmountFilled.doubleValue() / 1_000_000.0;
            }
            double priceCents = shares > 0 ? (usdcAmount / shares) * 100.0 : 50.0;

            return new DetectedTrade(
                    targetWallet,
                    "token:" + (tokenId.length() > 20 ? tokenId.substring(0, 20) + "..." : tokenId),
                    tokenId,
                    DetectedTrade.Side.YES, // solo compras; la logica de venta no esta implementada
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
