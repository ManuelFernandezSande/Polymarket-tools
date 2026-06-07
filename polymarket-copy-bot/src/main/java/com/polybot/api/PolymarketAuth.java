package com.polybot.api;

import com.fasterxml.jackson.databind.ObjectMapper;
import okhttp3.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.web3j.crypto.Credentials;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;

public class PolymarketAuth {

    private static final Logger log = LoggerFactory.getLogger(PolymarketAuth.class);

    // Las credenciales se cargan exclusivamente desde el .env (POLY_API_KEY, POLY_API_SECRET, POLY_API_PASSPHRASE)

    private final Credentials credentials;
    private final String funderAddress;
    private final OkHttpClient http;
    private final ObjectMapper json;

    // Estas variables se asignan en authenticate()
    private String apiKey;
    private String apiSecret;
    private String apiPassphrase;

    public PolymarketAuth(Credentials credentials, String funderAddress) {
        this.credentials = credentials;
        this.funderAddress = funderAddress;
        this.http = new OkHttpClient.Builder()
                .connectTimeout(10, TimeUnit.SECONDS)
                .readTimeout(10, TimeUnit.SECONDS)
                .build();
        this.json = new ObjectMapper();
    }

    /**
     * Autenticación: usa las credenciales del .env si están presentes,
     * y cae de vuelta a las constantes hardcodeadas.
     * Para renovar sin recompilar: añade POLY_API_KEY, POLY_API_SECRET,
     * POLY_API_PASSPHRASE al .env y reinicia el bot.
     */
    public boolean authenticate() {
        try {
            io.github.cdimascio.dotenv.Dotenv dotenv = io.github.cdimascio.dotenv.Dotenv.configure().ignoreIfMissing()
                    .load();

            this.apiKey = dotenv.get("POLY_API_KEY");
            this.apiSecret = dotenv.get("POLY_API_SECRET");
            this.apiPassphrase = dotenv.get("POLY_API_PASSPHRASE");

            if (apiKey == null || apiKey.isBlank() || apiKey.startsWith("PON_")) {
                log.error("❌ POLY_API_KEY no configurada en .env. Ejecuta credenciales.py para generarla.");
                return false;
            }

            log.info("Autenticación exitosa usando API key del .env: {}...",
                    apiKey.length() > 8 ? apiKey.substring(0, 8) : apiKey);
            return true;
        } catch (Exception e) {
            log.error("Error en autenticación: {}", e.getMessage(), e);
            return false;
        }
    }

    /**
     * Genera la firma HMAC-SHA256 para una petición REST.
     */
    public String generateSignature(String method, String path, String body, long timestamp) throws Exception {
        String message = timestamp + method + path + (body != null ? body : "");

        // Polymarket usa base64 URL-safe para decodificar el secreto y codificar la
        // firma
        byte[] secretBytes = Base64.getUrlDecoder().decode(apiSecret);

        Mac hmac = Mac.getInstance("HmacSHA256");
        SecretKeySpec keySpec = new SecretKeySpec(secretBytes, "HmacSHA256");
        hmac.init(keySpec);
        byte[] signatureBytes = hmac.doFinal(message.getBytes(StandardCharsets.UTF_8));
        log.debug("Mensaje a firmar: {}", message);
        // Salida en base64 URL-safe CON padding (igual que Python: base64.urlsafe_b64encode)
        String sig = Base64.getUrlEncoder().encodeToString(signatureBytes);
        log.debug("Firma generada: {}", sig);
        return sig;
    }

    /**
     * Devuelve los headers necesarios para una petición autenticada.
     */
    public Map<String, String> getAuthHeaders(String method, String path, String body) throws Exception {
        long timestamp = System.currentTimeMillis() / 1000;
        String signature = generateSignature(method, path, body, timestamp);

        Map<String, String> headers = new HashMap<>();
        headers.put("POLY_API_KEY", apiKey);
        headers.put("POLY_PASSPHRASE", apiPassphrase);
        headers.put("POLY_TIMESTAMP", String.valueOf(timestamp));
        headers.put("POLY_SIGNATURE", signature);
        headers.put("POLY_ADDRESS", credentials.getAddress()); // ¡Añadido!
        return headers;
    }

    // Getters
    public String getApiKey() {
        return apiKey;
    }

    public String getApiSecret() {
        return apiSecret;
    }

    public String getApiPassphrase() {
        return apiPassphrase;
    }

    public String getFunderAddress() {
        return funderAddress;
    }
}