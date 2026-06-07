package com.polybot.executor;

import org.web3j.crypto.*;
import org.web3j.utils.Numeric;
import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.security.SecureRandom;
import java.util.Arrays;

public class OrderSigner {

    private final Credentials credentials; // EOA

    private static final String DOMAIN_NAME = "Polymarket CTF Exchange";
    private static final String DOMAIN_VERSION = "1";
    private static final BigInteger CHAIN_ID = BigInteger.valueOf(137);
    // Polymarket CTF Exchange contract on Polygon mainnet
    private static final String VERIFYING_CONTRACT = "0x4bFb41d5B3570DeFd03C39a9A4D8dE6Bd8B8982E";

    private static final String EIP712_DOMAIN_TYPE_HASH = Hash
            .sha3String("EIP712Domain(string name,string version,uint256 chainId,address verifyingContract)");
    private static final String ORDER_TYPE_HASH = Hash.sha3String(
            "Order(uint256 salt,address maker,address signer,address taker,uint256 tokenId,uint256 makerAmount,uint256 takerAmount,uint256 expiration,uint256 nonce,uint256 feeRateBps,uint8 side,uint8 signatureType)");

    public OrderSigner(Credentials credentials) {
        this.credentials = credentials;
    }

    public String signOrder(OrderParams params, String proxyAddress) throws Exception {
        // Log de todos los parámetros
        System.out.println("🔧 Parámetros de la orden:");
        System.out.println("   salt: " + params.salt);
        System.out.println("   tokenId: " + params.tokenId);
        System.out.println("   makerAmount: " + params.makerAmount);
        System.out.println("   takerAmount: " + params.takerAmount);
        System.out.println("   side: " + params.side);
        System.out.println("   expiration: " + params.expiration);
        System.out.println("   nonce: " + params.nonce);
        System.out.println("   feeRateBps: " + params.feeRateBps);
        System.out.println("   proxy (maker): " + proxyAddress);
        System.out.println("   signer (EOA): " + credentials.getAddress());
        byte[] domainSeparator = hashDomain();
        byte[] structHash = hashOrder(params, proxyAddress);
        byte[] digest = Hash.sha3(concat(new byte[] { 0x19, 0x01 }, domainSeparator, structHash));
        System.out.println("🔍 Digest (hex): " + Numeric.toHexString(digest));
        Sign.SignatureData sig = Sign.signMessage(digest, credentials.getEcKeyPair(), false);
        byte[] signatureBytes = concat(sig.getR(), sig.getS(), sig.getV());
        return Numeric.toHexString(signatureBytes);
    }

    private byte[] hashDomain() {
        byte[] encoded = abiEncode(
                hexToBytes(EIP712_DOMAIN_TYPE_HASH),
                hashString(DOMAIN_NAME),
                hashString(DOMAIN_VERSION),
                uint256(CHAIN_ID),
                address(VERIFYING_CONTRACT));
        return Hash.sha3(encoded);
    }

    private byte[] hashOrder(OrderParams params, String proxyAddress) {
        byte[] encoded = abiEncode(
                hexToBytes(ORDER_TYPE_HASH),
                uint256(params.salt),
                address(proxyAddress), // maker = proxy
                address(credentials.getAddress()), // signer = EOA
                address("0x0000000000000000000000000000000000000000"),
                uint256(params.tokenId),
                uint256(params.makerAmount),
                uint256(params.takerAmount),
                uint256(params.expiration),
                uint256(params.nonce),
                uint256(BigInteger.valueOf(params.feeRateBps)),
                uint256(BigInteger.valueOf(params.side)), // side como uint256 (luego se trunca a uint8)
                uint256(BigInteger.ZERO) // signatureType = 0 (EOA directo, sin proxy)
        );
        return Hash.sha3(encoded);
    }

    // === Utilidades ABI ===
    private byte[] abiEncode(byte[]... parts) {
        int total = 0;
        for (byte[] p : parts)
            total += p.length;
        ByteBuffer buf = ByteBuffer.allocate(total);
        for (byte[] p : parts)
            buf.put(p);
        return buf.array();
    }

    // ¡CORREGIDO! Usa Numeric.toBytesPadded
    private byte[] uint256(BigInteger value) {
        return Numeric.toBytesPadded(value, 32);
    }

    private byte[] address(String addr) {
        String clean = addr.startsWith("0x") ? addr.substring(2) : addr;
        byte[] addrBytes = Numeric.hexStringToByteArray(clean);
        byte[] padded = new byte[32];
        System.arraycopy(addrBytes, 0, padded, 12, 20);
        return padded;
    }

    private byte[] hexToBytes(String hex) {
        return Numeric.hexStringToByteArray(hex);
    }

    private byte[] hashString(String str) {
        return Hash.sha3(str.getBytes());
    }

    private byte[] concat(byte[]... arrays) {
        int len = 0;
        for (byte[] a : arrays)
            len += a.length;
        byte[] result = new byte[len];
        int pos = 0;
        for (byte[] a : arrays) {
            System.arraycopy(a, 0, result, pos, a.length);
            pos += a.length;
        }
        return result;
    }

    public static class OrderParams {
        public final BigInteger salt;
        public final BigInteger tokenId;
        public final BigInteger makerAmount;
        public final BigInteger takerAmount;
        public final int side; // 0 BUY, 1 SELL
        public final BigInteger expiration = BigInteger.ZERO;
        public final BigInteger nonce = BigInteger.ZERO;
        public final int feeRateBps = 0;

        public OrderParams(BigInteger salt, BigInteger tokenId, BigInteger makerAmount, BigInteger takerAmount,
                int side) {
            this.salt = salt;
            this.tokenId = tokenId;
            this.makerAmount = makerAmount;
            this.takerAmount = takerAmount;
            this.side = side;
        }
    }
}