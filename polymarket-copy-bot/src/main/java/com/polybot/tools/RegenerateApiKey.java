package com.polybot.tools;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import okhttp3.*;
import org.web3j.crypto.Credentials;
import org.web3j.crypto.Hash;
import org.web3j.crypto.Sign;
import org.web3j.utils.Numeric;
import io.github.cdimascio.dotenv.Dotenv;

import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.concurrent.TimeUnit;

/**
 * Regenera las credenciales del CLOB de Polymarket derivándolas de tu clave
 * privada.
 * Uso: mvn exec:java -Dexec.mainClass="com.polybot.tools.RegenerateApiKey"
 *
 * Pega los valores impresos en tu archivo .env (nunca en el codigo ni en un issue).
 */
public class RegenerateApiKey {

    // ── EIP-712 ClobAuthDomain ──────────────────────────────────────────────────
    private static final String DOMAIN_NAME = "ClobAuthDomain";
    private static final String DOMAIN_VERSION = "1";
    private static final long CHAIN_ID = 137L;
    // ClobAuthDomain no usa verifyingContract real (address zero)
    private static final String VERIFYING_CONTRACT = "0x0000000000000000000000000000000000000000";

    private static final String MSG_TO_SIGN = "This message attests that I control the given wallet";

    // Poly CLOB REST
    private static final String CLOB_BASE = "https://clob.polymarket.com";

    public static void main(String[] args) throws Exception {
        // Carga la clave privada del .env o del primer argumento
        String privateKey;
        String funderAddress;
        if (args.length >= 1) {
            privateKey = args[0];
            funderAddress = args.length >= 2 ? args[1] : null;
        } else {
            Dotenv dotenv = Dotenv.configure().ignoreIfMissing().load();
            privateKey = dotenv.get("PRIVATE_KEY");
            funderAddress = dotenv.get("POLY_FUNDER_ADDRESS", dotenv.get("MY_WALLET_ADDRESS", ""));
        }

        if (privateKey == null || privateKey.isBlank()) {
            System.err.println("ERROR: No se encontró PRIVATE_KEY. Añádela al .env o pásala como primer argumento.");
            System.exit(1);
        }

        Credentials creds = Credentials.create(privateKey);
        String signerAddress = creds.getAddress();

        System.out.println("==============================================");
        System.out.println("  Polymarket CLOB — Regenerar API Key");
        System.out.println("==============================================");
        System.out.println("  EOA (signer): " + signerAddress);
        System.out.println("  Funder/Proxy: " + (funderAddress != null ? funderAddress : "(mismo que EOA)"));
        System.out.println();

        long timestamp = Instant.now().getEpochSecond();
        int nonce = 0;

        // 1. Construir y firmar el mensaje EIP-712 ClobAuthDomain
        byte[] domainSep = hashDomain();
        byte[] structHash = hashClobAuth(signerAddress, timestamp, nonce);
        byte[] digest = keccak256(concat(new byte[] { 0x19, 0x01 }, domainSep, structHash));

        System.out.println("  Timestamp : " + timestamp);
        System.out.println("  Nonce     : " + nonce);
        System.out.println("  Digest    : " + Numeric.toHexString(digest));

        Sign.SignatureData sig = Sign.signMessage(digest, creds.getEcKeyPair(), false);
        byte[] sigBytes = concat(sig.getR(), sig.getS(), sig.getV());
        String sigHex = Numeric.toHexString(sigBytes);
        System.out.println("  Firma L1  : " + sigHex.substring(0, 20) + "...");
        System.out.println();

        // 2. Llamar GET /auth/api-key con headers L1
        OkHttpClient http = new OkHttpClient.Builder()
                .connectTimeout(15, TimeUnit.SECONDS)
                .readTimeout(15, TimeUnit.SECONDS)
                .build();
        ObjectMapper json = new ObjectMapper();

        // GET /auth/derive-api-key — derives API credentials from a wallet's L1 EIP-712
        // signature
        Request request = new Request.Builder()
                .url(CLOB_BASE + "/auth/derive-api-key")
                .get()
                .header("Accept", "application/json")
                .header("POLY_ADDRESS", signerAddress)
                .header("POLY_SIGNATURE", sigHex)
                .header("POLY_TIMESTAMP", String.valueOf(timestamp))
                .header("POLY_NONCE", String.valueOf(nonce))
                .build();

        System.out.println("  Llamando GET " + CLOB_BASE + "/auth/derive-api-key ...");

        try (Response response = http.newCall(request).execute()) {
            String body = response.body() != null ? response.body().string() : "";
            System.out.println("  HTTP " + response.code());   // el cuerpo lleva el secreto: no se imprime
            System.out.println();

            if (!response.isSuccessful()) {
                System.err.println("ERROR: No se pudo obtener API key. Código HTTP " + response.code());
                System.err.println("Asegúrate de que la wallet " + signerAddress + " tiene cuenta en Polymarket.");
                System.exit(1);
            }

            JsonNode root = json.readTree(body);
            String apiKey = root.path("apiKey").asText();
            String apiSecret = root.path("secret").asText();
            String apiPassphrase = root.path("passphrase").asText();

            System.out.println("==============================================");
            System.out.println("  ✅ NUEVAS CREDENCIALES GENERADAS");
            System.out.println("==============================================");
            System.out.println();
            System.out.println("  Pega estas tres lineas en tu archivo .env.");
            System.out.println("  Son secretas: NO las pongas en el codigo, NO las subas a git y NO las");
            System.out.println("  compartas en un issue ni en un log. Despues, borra esta salida de la terminal.");
            System.out.println();
            System.out.println("POLY_API_KEY=" + apiKey);
            System.out.println("POLY_API_SECRET=" + apiSecret);
            System.out.println("POLY_API_PASSPHRASE=" + apiPassphrase);
            System.out.println();
        }
    }

    // ── EIP-712 helpers ─────────────────────────────────────────────────────────

    private static byte[] hashDomain() {
        // ClobAuthDomain has NO verifyingContract — only name, version, chainId
        // Source:
        // https://github.com/Polymarket/clob-client/blob/main/src/signing/eip712.ts
        String typeHash = "EIP712Domain(string name,string version,uint256 chainId)";
        byte[] encoded = concat(
                keccak256(typeHash.getBytes(StandardCharsets.UTF_8)),
                keccak256(DOMAIN_NAME.getBytes(StandardCharsets.UTF_8)),
                keccak256(DOMAIN_VERSION.getBytes(StandardCharsets.UTF_8)),
                uint256(BigInteger.valueOf(CHAIN_ID)));
        return keccak256(encoded);
    }

    private static byte[] hashClobAuth(String walletAddress, long timestamp, int nonce) {
        // ClobAuth(address address,string timestamp,uint256 nonce,string message)
        String typeHash = "ClobAuth(address address,string timestamp,uint256 nonce,string message)";
        byte[] encoded = concat(
                keccak256(typeHash.getBytes(StandardCharsets.UTF_8)),
                address(walletAddress),
                keccak256(String.valueOf(timestamp).getBytes(StandardCharsets.UTF_8)),
                uint256(BigInteger.valueOf(nonce)),
                keccak256(MSG_TO_SIGN.getBytes(StandardCharsets.UTF_8)));
        return keccak256(encoded);
    }

    private static byte[] uint256(BigInteger value) {
        return Numeric.toBytesPadded(value, 32);
    }

    private static byte[] address(String addr) {
        String clean = addr.startsWith("0x") ? addr.substring(2) : addr;
        byte[] addrBytes = Numeric.hexStringToByteArray(clean);
        byte[] padded = new byte[32];
        System.arraycopy(addrBytes, 0, padded, 12, 20);
        return padded;
    }

    private static byte[] keccak256(byte[] input) {
        return Hash.sha3(input);
    }

    private static byte[] concat(byte[]... arrays) {
        int len = 0;
        for (byte[] a : arrays)
            len += a.length;
        ByteBuffer buf = ByteBuffer.allocate(len);
        for (byte[] a : arrays)
            buf.put(a);
        return buf.array();
    }
}
