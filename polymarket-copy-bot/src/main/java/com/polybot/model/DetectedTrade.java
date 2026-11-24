package com.polybot.model;

import java.util.Locale;

/**
 * Una compra detectada de una cuenta seguida.
 */
public class DetectedTrade {

    public enum Side { YES, NO }

    /** Direccion del ExchangeV3 (Polymarket Protocol V2): sus compras se copian por position_id. */
    public static final String EXCHANGE_V3 = "0xe3333700ca9d93003f00f0f71f8515005f6c00aa";

    private final String sourceWallet;    // wallet que estamos copiando
    private final String marketId;        // etiqueta legible del token
    private final String tokenId;         // token (o posicion, en V3) comprado
    private final Side   side;
    private final double priceCents;      // precio pagado por la cuenta seguida (0-100)
    private final double amountUsdc;      // importe de su compra
    private final String txHash;
    private final String exchange;        // exchange que emitio el evento (minusculas)
    private final long   detectedAt;

    public DetectedTrade(String sourceWallet, String marketId, String tokenId,
                         Side side, double priceCents, double amountUsdc, String txHash) {
        this(sourceWallet, marketId, tokenId, side, priceCents, amountUsdc, txHash, "");
    }

    public DetectedTrade(String sourceWallet, String marketId, String tokenId, Side side, double priceCents,
                         double amountUsdc, String txHash, String exchange) {
        this.sourceWallet = sourceWallet;
        this.marketId     = marketId;
        this.tokenId      = tokenId;
        this.side         = side;
        this.priceCents   = priceCents;
        this.amountUsdc   = amountUsdc;
        this.txHash       = txHash;
        this.exchange     = exchange == null ? "" : exchange.toLowerCase(Locale.ROOT);
        this.detectedAt   = System.currentTimeMillis();
    }

    public String getSourceWallet()  { return sourceWallet; }
    public String getMarketId()      { return marketId; }
    public String getTokenId()       { return tokenId; }
    public Side   getSide()          { return side; }
    public double getPriceCents()    { return priceCents; }
    public double getAmountUsdc()    { return amountUsdc; }
    public String getTxHash()        { return txHash; }
    public String getExchange()      { return exchange; }
    public boolean isExchangeV3()    { return EXCHANGE_V3.equals(exchange); }
    public long   getDetectedAt()    { return detectedAt; }

    @Override
    public String toString() {
        return String.format(Locale.US, "[%s] %s -> %s a %.1fc | $%.2f USDC | tx: %s | exchange: %s",
                sourceWallet, marketId, side, priceCents, amountUsdc, txHash, exchange);
    }
}
