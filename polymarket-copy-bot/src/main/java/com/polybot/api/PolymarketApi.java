package com.polybot.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import okhttp3.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.math.BigInteger;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.TimeUnit;

public class PolymarketApi {

    private static final Logger log = LoggerFactory.getLogger(PolymarketApi.class);
    private static final String BASE_URL = "https://clob.polymarket.com";
    private static final MediaType JSON_TYPE = MediaType.get("application/json; charset=utf-8");

    private final OkHttpClient http;
    private final ObjectMapper json;
    private PolymarketAuth auth;
    private String funderAddress;

    public PolymarketApi() {
        this.http = new OkHttpClient.Builder()
                .connectTimeout(10, TimeUnit.SECONDS)
                .readTimeout(10, TimeUnit.SECONDS)
                .build();
        this.json = new ObjectMapper();
    }

    public void setAuth(PolymarketAuth auth) {
        this.auth = auth;
        this.funderAddress = auth.getFunderAddress();
    }

    /**
     * Valida que el API key sea aceptado por el CLOB.
     * Llama a GET /auth/api-key y loguea el resultado.
     */
    public boolean validateApiKey() {
        try {
            Map<String, String> headers = auth.getAuthHeaders("GET", "/auth/api-key", "");
            Request.Builder reqBuilder = new Request.Builder()
                    .url(BASE_URL + "/auth/api-key")
                    .get()
                    .header("Accept", "application/json");
            for (Map.Entry<String, String> entry : headers.entrySet()) {
                reqBuilder.header(entry.getKey(), entry.getValue());
            }
            try (Response response = http.newCall(reqBuilder.build()).execute()) {
                String respBody = response.body() != null ? response.body().string() : "";
                if (response.isSuccessful()) {
                    log.info("API key valida. Respuesta del CLOB: {}", respBody);
                    return true;
                } else if (response.code() == 405) {
                    // El endpoint GET /auth/api-key no esta soportado en esta version del CLOB.
                    // La API key fue generada con py_clob_client y se asume valida.
                    log.info("Validacion de API key omitida (405 - endpoint no soportado). Continuando...");
                    return true;
                } else if (response.code() == 401 || response.code() == 403) {
                    log.error("API key INVALIDA o EXPIRADA ({}) - {}", response.code(), respBody);
                    log.error("Ejecuta nuevascredenciales.py para regenerarla.");
                    return false;
                } else {
                    log.warn("Respuesta inesperada al validar API key ({}) - {}. Continuando...", response.code(), respBody);
                    return true;
                }
            }
        } catch (Exception e) {
            log.error("Error validando API key: {}", e.getMessage(), e);
            return false;
        }
    }

    public Optional<String> submitOrder(
            String maker,
            String signer,
            BigInteger tokenId,
            BigInteger makerAmount,
            BigInteger takerAmount,
            int side,
            BigInteger salt,
            String signature) {
        try {
            ObjectNode order = json.createObjectNode();
            order.put("salt", salt.toString());
            order.put("maker", maker);
            order.put("signer", signer);
            order.put("taker", "0x0000000000000000000000000000000000000000");
            order.put("tokenId", tokenId.toString());
            order.put("makerAmount", makerAmount.toString());
            order.put("takerAmount", takerAmount.toString());
            order.put("expiration", "0");
            order.put("nonce", "0");
            order.put("feeRateBps", "0");
            order.put("side", side == 0 ? "BUY" : "SELL");
            order.put("signatureType", 0);

            ObjectNode body = json.createObjectNode();
            body.set("order", order);
            body.put("signature", signature);
            body.put("owner", funderAddress); // proxy address (NOT the api key)
            body.put("orderType", "GTC");

            String bodyStr = json.writeValueAsString(body);

            Request.Builder reqBuilder = new Request.Builder()
                    .url(BASE_URL + "/order")
                    .post(RequestBody.create(bodyStr, JSON_TYPE))
                    .header("Accept", "application/json")
                    .header("Content-Type", "application/json");

            if (auth != null) {
                Map<String, String> authHeaders = auth.getAuthHeaders("POST", "/order", bodyStr);
                for (Map.Entry<String, String> entry : authHeaders.entrySet()) {
                    reqBuilder.header(entry.getKey(), entry.getValue());
                }
            }

            try (Response response = http.newCall(reqBuilder.build()).execute()) {
                String respBody = response.body() != null ? response.body().string() : "";
                if (!response.isSuccessful()) {
                    log.error("Error enviando orden al CLOB: {} - {}", response.code(), respBody);
                    return Optional.empty();
                }
                JsonNode resp = json.readTree(respBody);
                String orderId = resp.path("orderID").asText();
                log.info("Orden enviada correctamente. OrderID: {}", orderId);
                return Optional.of(orderId);
            }

        } catch (Exception e) {
            log.error("Error en submitOrder API: {}", e.getMessage(), e);
            return Optional.empty();
        }
    }

    public Optional<Double> getCurrentPrice(String tokenId) {
        String url = BASE_URL + "/book?token_id=" + tokenId;
        return get(url).map(body -> {
            try {
                JsonNode root = json.readTree(body);
                JsonNode asks = root.path("asks");
                if (asks.isArray() && asks.size() > 0) {
                    return asks.get(0).path("price").asDouble() * 100;
                }
            } catch (Exception e) {
                log.warn("Error obteniendo precio: {}", e.getMessage());
            }
            return null;
        });
    }

    private Optional<String> get(String url) {
        Request request = new Request.Builder()
                .url(url)
                .header("Accept", "application/json")
                .build();
        try (Response response = http.newCall(request).execute()) {
            if (!response.isSuccessful()) {
                log.warn("API error {} para {}", response.code(), url);
                return Optional.empty();
            }
            return Optional.ofNullable(response.body()).map(b -> {
                try {
                    return b.string();
                } catch (IOException e) {
                    return null;
                }
            });
        } catch (IOException e) {
            log.warn("Error HTTP: {}", e.getMessage());
            return Optional.empty();
        }
    }
}