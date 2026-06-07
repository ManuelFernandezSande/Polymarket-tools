package com.polybot.config;

import io.github.cdimascio.dotenv.Dotenv;
import java.util.Arrays;
import java.util.List;

public class BotConfig {

    private final String privateKey;
    private final String myWalletAddress;
    private final String funderAddress;
    private final String polygonRpcUrl;
    private final String polygonWsUrl;
    private final List<String> targetWallets;
    private final int minPriceCents;
    private final int maxPriceCents;
    private final int copyDelaySeconds;
    private final boolean dryRun;

    private BotConfig(Dotenv env) {
        this.privateKey       = env.get("PRIVATE_KEY");
        this.myWalletAddress  = env.get("MY_WALLET_ADDRESS");
        this.funderAddress    = env.get("POLY_FUNDER_ADDRESS", env.get("MY_WALLET_ADDRESS"));
        this.polygonRpcUrl    = env.get("POLYGON_RPC_URL");
        this.polygonWsUrl     = env.get("POLYGON_WS_URL");
        this.targetWallets    = Arrays.asList(env.get("TARGET_WALLETS").split(","));
        this.minPriceCents    = Integer.parseInt(env.get("MIN_PRICE_CENTS", "5"));
        this.maxPriceCents    = Integer.parseInt(env.get("MAX_PRICE_CENTS", "95"));
        this.copyDelaySeconds = Integer.parseInt(env.get("COPY_DELAY_SECONDS", "3"));
        this.dryRun           = Boolean.parseBoolean(env.get("DRY_RUN", "true"));
    }

    public static BotConfig load() {
        Dotenv dotenv = Dotenv.configure()
                .ignoreIfMissing()
                .load();
        return new BotConfig(dotenv);
    }

    public String getPrivateKey()           { return privateKey; }
    public String getMyWalletAddress()      { return myWalletAddress; }
    public String getFunderAddress()        { return funderAddress; }
    public String getPolygonRpcUrl()        { return polygonRpcUrl; }
    public String getPolygonWsUrl()         { return polygonWsUrl; }
    public List<String> getTargetWallets()  { return targetWallets; }
    public int getMinPriceCents()           { return minPriceCents; }
    public int getMaxPriceCents()           { return maxPriceCents; }
    public int getCopyDelaySeconds()        { return copyDelaySeconds; }
    public boolean isDryRun()               { return dryRun; }
}
