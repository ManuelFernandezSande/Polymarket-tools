package com.polybot.parser;

import com.polybot.model.DetectedTrade;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.web3j.protocol.core.methods.response.EthBlock;

import java.math.BigInteger;
import java.util.Optional;

/**
 * Decodifica el campo `input` de una transacción de Polymarket
 * para extraer los detalles de la apuesta (mercado, lado, precio, cantidad).
 *
 * Polymarket usa el CTF Exchange con la función fillOrder(Order, uint256).
 * El ABI completo está en: https://polygonscan.com/address/0x4bFb41d5B3570DeFd03C39a9A4D8dE6Bd8B8982E
 *
 * NOTA: La decodificación completa del ABI requiere implementar el encoding
 * de Solidity. Este parser implementa la lógica básica y tiene comentarios
 * donde debes completar según el ABI exacto.
 */
public class PolymarketParser {

    private static final Logger log = LoggerFactory.getLogger(PolymarketParser.class);

    // Selector de función fillOrder (primeros 4 bytes del keccak256 del signature)
    private static final String FILL_ORDER_SELECTOR       = "0x5a1eb39c";
    // Selector de fillOrders (plural, para batch)
    private static final String FILL_ORDERS_SELECTOR      = "0xe8f4126e";
    // matchOrders
    private static final String MATCH_ORDERS_SELECTOR     = "0xe6cbe351";

    /**
     * Intenta parsear una transacción como una apuesta de Polymarket.
     * Devuelve Optional.empty() si no es una apuesta reconocida.
     */
    public Optional<DetectedTrade> parse(EthBlock.TransactionObject tx) {
        String input = tx.getInput();
        if (input == null || input.length() < 10) return Optional.empty();

        String selector = input.substring(0, 10).toLowerCase();

        try {
            if (selector.equals(FILL_ORDER_SELECTOR)) {
                return parseFillOrder(tx, input);
            } else if (selector.equals(FILL_ORDERS_SELECTOR)) {
                return parseFillOrders(tx, input);
            } else if (selector.equals(MATCH_ORDERS_SELECTOR)) {
                return parseMatchOrders(tx, input);
            }
        } catch (Exception e) {
            log.warn("Error parseando tx {}: {}", tx.getHash(), e.getMessage());
        }

        return Optional.empty();
    }

    /**
     * Parsea una orden simple fillOrder(Order order, uint256 fillAmount).
     *
     * La estructura Order de Polymarket:
     * - salt         uint256
     * - maker        address
     * - signer       address
     * - taker        address
     * - tokenId      uint256   ← ID del token YES/NO
     * - makerAmount  uint256   ← cantidad de tokens
     * - takerAmount  uint256   ← cantidad de USDC
     * - expiration   uint256
     * - nonce        uint256
     * - feeRateBps   uint256
     * - side         uint8     ← 0=BUY, 1=SELL
     * - signatureType uint8
     */
    private Optional<DetectedTrade> parseFillOrder(EthBlock.TransactionObject tx, String input) {
        // Eliminar el selector (8 chars hex = 4 bytes)
        String data = input.substring(10);

        // Cada parámetro ABI ocupa 32 bytes = 64 chars hex
        // La struct Order está encodeada como tupla
        // Posición de cada campo en la tupla:
        // [0]  salt         = data[0..64]
        // [1]  maker        = data[64..128]
        // [2]  signer       = data[128..192]
        // [3]  taker        = data[192..256]
        // [4]  tokenId      = data[256..320]
        // [5]  makerAmount  = data[320..384]
        // [6]  takerAmount  = data[384..448]
        // [7]  expiration   = data[448..512]
        // [8]  nonce        = data[512..576]
        // [9]  feeRateBps   = data[576..640]
        // [10] side         = data[640..704]
        // [11] signatureType= data[704..768]
        // fillAmount (parámetro 2 de la función): data[768..832]

        if (data.length() < 832) {
            log.debug("Datos insuficientes para fillOrder");
            return Optional.empty();
        }

        String tokenIdHex   = data.substring(256, 320);
        String makerAmountHex = data.substring(320, 384);
        String takerAmountHex = data.substring(384, 448);
        String sideHex      = data.substring(640, 704);

        BigInteger tokenId    = new BigInteger(tokenIdHex, 16);
        BigInteger makerAmount = new BigInteger(makerAmountHex, 16);
        BigInteger takerAmount = new BigInteger(takerAmountHex, 16);
        int side              = Integer.parseInt(sideHex.replaceAll("^0+", "0"), 16);

        // USDC tiene 6 decimales en Polygon
        double usdcAmount = takerAmount.doubleValue() / 1_000_000.0;

        // El precio en cents = takerAmount / (makerAmount + takerAmount) * 100
        // (aproximación para órdenes BUY)
        double priceCents = calculatePrice(makerAmount, takerAmount, side);

        DetectedTrade.Side tradeSide = (side == 0)
                ? DetectedTrade.Side.YES  // BUY = apostando a que ocurre
                : DetectedTrade.Side.NO;  // SELL = apostando a que no ocurre

        // El marketId se puede obtener de la API de Polymarket con el tokenId
        // Por ahora usamos el tokenId como identificador
        String marketId = resolveMarketId(tokenId.toString());

        DetectedTrade trade = new DetectedTrade(
                tx.getFrom(),
                marketId,
                tokenId.toString(),
                tradeSide,
                priceCents,
                usdcAmount,
                tx.getHash()
        );

        return Optional.of(trade);
    }

    /**
     * Para batch de órdenes, parseamos la primera orden del array.
     */
    private Optional<DetectedTrade> parseFillOrders(EthBlock.TransactionObject tx, String input) {
        // fillOrders(Order[] orders, uint256[] fillAmounts)
        // La estructura es similar pero con un array. Tomamos la primera orden.
        log.debug("fillOrders detectado, parseando primera orden del batch");
        // Por simplicidad delegamos al parser de orden simple si el formato lo permite
        // En producción deberías iterar todas las órdenes del batch
        return parseFillOrder(tx, input);
    }

    /**
     * matchOrders - cuando hay un maker y un taker que se casan.
     */
    private Optional<DetectedTrade> parseMatchOrders(EthBlock.TransactionObject tx, String input) {
        log.debug("matchOrders detectado en tx {}", tx.getHash());
        // Similar a fillOrder pero con dos órdenes. Parseamos la orden del maker.
        return parseFillOrder(tx, input);
    }

    /**
     * Calcula el precio en centavos a partir de los amounts de la orden.
     * Para una orden BUY: precio = takerAmount / (makerAmount + takerAmount) * 100
     */
    private double calculatePrice(BigInteger makerAmount, BigInteger takerAmount, int side) {
        if (makerAmount.add(takerAmount).compareTo(BigInteger.ZERO) == 0) return 50.0;

        double total = makerAmount.doubleValue() + takerAmount.doubleValue();

        if (side == 0) { // BUY
            // makerAmount = tokens comprados, takerAmount = USDC pagados
            return (takerAmount.doubleValue() / total) * 100.0;
        } else { // SELL
            return (makerAmount.doubleValue() / total) * 100.0;
        }
    }

    /**
     * Resuelve el marketId a partir del tokenId consultando la API de Polymarket.
     * Por ahora devuelve el tokenId directamente.
     * TODO: implementar llamada a https://clob.polymarket.com/markets?clob_token_ids=<tokenId>
     */
    private String resolveMarketId(String tokenId) {
        return "token:" + tokenId;
    }
}
