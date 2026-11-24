package com.polybot.executor;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.BufferedReader;
import java.io.File;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Envio y consulta de ordenes. La implementacion real llama a place_order.py; los tests
 * usan una falsa.
 */
public interface OrderGateway {

    /** Resultado de una compra o de una consulta. */
    final class Result {
        /** LLENADA, PARCIAL, SIN_CONTRAPARTIDA, PENDIENTE, CANCELADA, ERROR o DESCONOCIDO. */
        public String status = "DESCONOCIDO";
        public String orderId = "";
        public String error = "";
        public double filledShares = 0;
        public double paidUsdc = 0;

        public static Result of(String status, String orderId, double shares, double paid) {
            Result r = new Result();
            r.status = status;
            r.orderId = orderId;
            r.filledShares = shares;
            r.paidUsdc = paid;
            return r;
        }

        /** Estado final: ya se sabe lo que se gasto. */
        public boolean isFinal() {
            return status.equals("LLENADA") || status.equals("PARCIAL") || status.equals("SIN_CONTRAPARTIDA")
                    || status.equals("CANCELADA") || status.equals("ERROR");
        }
    }

    Result buy(String tokenId, double limitPrice, double amountUsdc, boolean exchangeV3);

    Result status(String orderId);

    /** Llama a place_order.py y lee la ultima linea JSON de su salida. */
    final class Python implements OrderGateway {
        private static final String SCRIPT = "place_order.py";
        private final ObjectMapper json = new ObjectMapper();

        @Override
        public Result buy(String tokenId, double limitPrice, double amountUsdc, boolean exchangeV3) {
            List<String> cmd = new ArrayList<>(List.of(pythonCommand(), SCRIPT, tokenId, "BUY",
                    String.format(Locale.US, "%.2f", limitPrice), String.format(Locale.US, "%.2f", amountUsdc)));
            if (exchangeV3) cmd.add("V3");
            return run(cmd, true);
        }

        @Override
        public Result status(String orderId) {
            return run(List.of(pythonCommand(), SCRIPT, "STATUS", orderId), false);
        }

        /**
         * Si no se puede leer la respuesta de una COMPRA, el resultado es DESCONOCIDO (la
         * orden pudo llegar a Polymarket): el bot reserva el importe en vez de liberarlo.
         */
        private Result run(List<String> cmd, boolean isBuy) {
            try {
                ProcessBuilder pb = new ProcessBuilder(cmd);
                pb.directory(new File(System.getProperty("user.dir")));
                pb.redirectErrorStream(true);
                Process p = pb.start();
                StringBuilder out = new StringBuilder();
                try (BufferedReader rd = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = rd.readLine()) != null) out.append(line).append('\n');
                }
                p.waitFor();
                String[] lines = out.toString().trim().split("\n");
                JsonNode n = json.readTree(lines[lines.length - 1].trim());
                Result r = Result.of(n.path("status").asText("DESCONOCIDO"), n.path("order_id").asText(""),
                        n.path("filled_shares").asDouble(0), n.path("paid_usdc").asDouble(0));
                r.error = n.path("error").asText("");
                return r;
            } catch (Exception e) {
                Result r = new Result();
                r.status = isBuy ? "DESCONOCIDO" : "PENDIENTE";
                r.error = "no se pudo leer la respuesta de place_order.py: " + e.getMessage();
                return r;
            }
        }

        private static String pythonCommand() {
            String p = System.getenv("PYTHON");
            return (p != null && !p.isBlank()) ? p : "python";
        }
    }
}
