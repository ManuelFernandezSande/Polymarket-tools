package com.polybot.model;

/**
 * Representa una apuesta detectada en la wallet de un trader objetivo.
 */
public class DetectedTrade {

    public enum Side { YES, NO }

    private final String sourceWallet;    // Wallet que estamos copiando
    private final String marketId;        // ID del mercado en Polymarket
    private final String tokenId;         // ID del token (YES o NO) en el contrato
    private final Side   side;            // YES o NO
    private final double priceCents;      // Precio pagado en centavos (0-100)
    private final double amountUsdc;      // Cantidad apostada en USDC
    private final String txHash;          // Hash de la transacción original
    private final long   detectedAt;      // Timestamp de detección

    public DetectedTrade(String sourceWallet, String marketId, String tokenId,
                         Side side, double priceCents, double amountUsdc, String txHash) {
        this.sourceWallet = sourceWallet;
        this.marketId     = marketId;
        this.tokenId      = tokenId;
        this.side         = side;
        this.priceCents   = priceCents;
        this.amountUsdc   = amountUsdc;
        this.txHash       = txHash;
        this.detectedAt   = System.currentTimeMillis();
    }

    public String getSourceWallet()  { return sourceWallet; }
    public String getMarketId()      { return marketId; }
    public String getTokenId()       { return tokenId; }
    public Side   getSide()          { return side; }
    public double getPriceCents()    { return priceCents; }
    public double getAmountUsdc()    { return amountUsdc; }
    public String getTxHash()        { return txHash; }
    public long   getDetectedAt()    { return detectedAt; }

    @Override
    public String toString() {
        return String.format("[%s] %s → %s a %.1fc | $%.2f USDC | tx: %s",
                sourceWallet, marketId, side, priceCents, amountUsdc, txHash);
    }
}
