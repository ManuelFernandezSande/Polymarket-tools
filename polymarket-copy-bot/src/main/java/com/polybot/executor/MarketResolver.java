package com.polybot.executor;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import okhttp3.HttpUrl;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

/**
 * Dice a que mercado pertenece un token. El "Si" y el "No" de un mismo mercado son
 * tokens distintos pero comparten mercado (condition_id), y el tope de gasto es por mercado.
 */
public interface MarketResolver {

    /** condition_id del mercado del token, o null si no se pudo averiguar. */
    String marketOf(String tokenId);

    /** Consulta la Data API v2 de Polymarket (/v2/tokens) y recuerda las respuestas. */
    final class DataApi implements MarketResolver {
        private final OkHttpClient http = new OkHttpClient.Builder().callTimeout(15, TimeUnit.SECONDS).build();
        private final ObjectMapper json = new ObjectMapper();
        private final Map<String, String> cache = new ConcurrentHashMap<>();

        @Override
        public String marketOf(String tokenId) {
            String hit = cache.get(tokenId);
            if (hit != null) return hit;
            HttpUrl url = HttpUrl.parse("https://data-api.polymarket.com/v2/tokens").newBuilder()
                    .addQueryParameter("token_id", tokenId).build();
            for (int attempt = 0; attempt < 3; attempt++) {
                try (Response r = http.newCall(new Request.Builder().url(url).header("User-Agent", "polymarket-copy-bot").build()).execute()) {
                    if (r.isSuccessful() && r.body() != null) {
                        JsonNode data = json.readTree(r.body().string()).path("data");
                        if (data.isArray() && data.size() > 0) {
                            String cid = data.get(0).path("condition_id").asText("");
                            if (!cid.isEmpty()) {
                                cache.put(tokenId, cid);
                                String opposite = data.get(0).path("opposite_token_id").asText("");
                                if (!opposite.isEmpty()) cache.put(opposite, cid);
                                return cid;
                            }
                        }
                        return null;   // respuesta valida pero sin mercado
                    }
                } catch (Exception ignored) {
                    // reintentar
                }
                try {
                    Thread.sleep(1000L * (attempt + 1));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return null;
                }
            }
            return null;
        }
    }
}
