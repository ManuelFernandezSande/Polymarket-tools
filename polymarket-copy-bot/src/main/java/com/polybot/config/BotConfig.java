package com.polybot.config;

import io.github.cdimascio.dotenv.Dotenv;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Configuracion del bot leida del .env.
 *
 * DRY_RUN solo admite "true" o "false" (sin distinguir mayusculas). Cualquier otro valor
 * (p. ej. "treu") detiene el bot: antes se interpretaba como false y operaba con dinero real.
 */
public class BotConfig {

    private final String polygonRpcUrl;
    private final List<String> targetWallets;
    private final int minPriceCents;
    private final int maxPriceCents;
    private final int copyDelaySeconds;
    private final boolean dryRun;

    public BotConfig(String polygonRpcUrl, List<String> targetWallets, int minPriceCents, int maxPriceCents,
                     int copyDelaySeconds, boolean dryRun) {
        this.polygonRpcUrl = polygonRpcUrl;
        this.targetWallets = targetWallets;
        this.minPriceCents = minPriceCents;
        this.maxPriceCents = maxPriceCents;
        this.copyDelaySeconds = copyDelaySeconds;
        this.dryRun = dryRun;
    }

    public static BotConfig load() {
        Dotenv env = Dotenv.configure().ignoreIfMissing().load();
        List<String> wallets = new ArrayList<>();
        for (String w : env.get("TARGET_WALLETS", "").split(",")) {
            if (!w.isBlank()) wallets.add(w.trim());
        }
        return new BotConfig(
                env.get("POLYGON_RPC_URL"),
                wallets,
                Integer.parseInt(env.get("MIN_PRICE_CENTS", "5").trim()),
                Integer.parseInt(env.get("MAX_PRICE_CENTS", "95").trim()),
                Integer.parseInt(env.get("COPY_DELAY_SECONDS", "3").trim()),
                parseDryRun(env.get("DRY_RUN", "true")));
    }

    /** "true" o "false"; cualquier otra cosa es un error de configuracion. */
    public static boolean parseDryRun(String raw) {
        String v = raw == null ? "true" : raw.trim().toLowerCase(Locale.ROOT);
        if (v.equals("true")) return true;
        if (v.equals("false")) return false;
        throw new IllegalArgumentException("DRY_RUN debe ser exactamente 'true' o 'false' (es '" + raw
                + "'). El bot no arranca para no operar con dinero real por una errata.");
    }

    /** Comprueba lo que hace falta para vigilar la blockchain. */
    public void requireMonitorSettings() {
        if (polygonRpcUrl == null || polygonRpcUrl.isBlank()) {
            throw new IllegalArgumentException("Falta POLYGON_RPC_URL en el .env");
        }
        if (targetWallets.isEmpty()) {
            throw new IllegalArgumentException("Falta TARGET_WALLETS en el .env (wallets a copiar, separadas por comas)");
        }
    }

    /** URL del RPC sin la ruta (donde va la clave de Alchemy/Infura), para los logs. */
    public String maskedRpcUrl() {
        if (polygonRpcUrl == null) return "(sin configurar)";
        int scheme = polygonRpcUrl.indexOf("://");
        int slash = polygonRpcUrl.indexOf('/', scheme < 0 ? 0 : scheme + 3);
        return slash < 0 ? polygonRpcUrl : polygonRpcUrl.substring(0, slash) + "/***";
    }

    public String getPolygonRpcUrl()       { return polygonRpcUrl; }
    public List<String> getTargetWallets() { return targetWallets; }
    public int getMinPriceCents()          { return minPriceCents; }
    public int getMaxPriceCents()          { return maxPriceCents; }
    public int getCopyDelaySeconds()       { return copyDelaySeconds; }
    public boolean isDryRun()              { return dryRun; }
}
