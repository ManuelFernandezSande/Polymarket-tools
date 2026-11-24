package com.polybot.executor;

import com.polybot.config.BotConfig;
import com.polybot.logger.TradeLogger;
import com.polybot.model.DetectedTrade;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class BudgetPlannerTest {

    // ---------------------------------------------------------------- utilidades
    /** Ordenes simuladas: respuestas de compra y de consulta preparadas de antemano. */
    static class FakeGateway implements OrderGateway {
        final Deque<Result> buys = new ArrayDeque<>();
        Result statusAnswer = Result.of("PENDIENTE", "", 0, 0);
        final List<String> bought = new ArrayList<>();   // "token:importe"

        public Result buy(String tokenId, double limitPrice, double amountUsdc, boolean v3) {
            bought.add(tokenId + ":" + String.format(java.util.Locale.US, "%.2f", amountUsdc) + (v3 ? ":V3" : ""));
            return buys.isEmpty() ? Result.of("LLENADA", "x", amountUsdc / limitPrice, amountUsdc) : buys.poll();
        }

        public Result status(String orderId) {
            return statusAnswer;
        }
    }

    static final MarketResolver ONE_MARKET = token -> "M";   // Si ("si") y No ("no") del mismo mercado

    static TradeExecutor executor(Path dir, boolean dry, FakeGateway gw) {
        BotConfig cfg = new BotConfig(null, List.of(), 5, 95, 0, dry);
        return new TradeExecutor(cfg, new TradeLogger(dir.resolve("log.csv").toFile()),
                dir.resolve("estado.json").toFile(), gw, ONE_MARKET);
    }

    static DetectedTrade buy(String token, double usdc, double priceCents) {
        return new DetectedTrade("0xabc", "m", token, DetectedTrade.Side.YES, priceCents, usdc, "0x1");
    }

    // ---------------------------------------------------------------- reglas del presupuesto
    @Test
    void tramosDelReadme() {
        assertEquals(0, BudgetPlanner.targetTotal(499), 1e-9);
        assertEquals(1, BudgetPlanner.targetTotal(500), 1e-9);
        assertEquals(2, BudgetPlanner.targetTotal(2_000), 1e-9);
        assertEquals(3, BudgetPlanner.targetTotal(5_000), 1e-9);
        assertEquals(4, BudgetPlanner.targetTotal(1_000_000), 1e-9);
    }

    @Test
    void elMinimoDeAccionesNoSePasaDelTramo() {
        BudgetPlanner.Plan p = BudgetPlanner.plan(500, 0, 0.60, 5);   // 5 acciones a 0,60 = 3 $ > 1 $
        assertFalse(p.buy());
        assertTrue(p.skipReason.contains("minimo"));
        p = BudgetPlanner.plan(5_000, 0, 0.60, 5);
        assertTrue(p.buy());
        assertEquals(3.0, p.amountUsdc, 1e-9);
    }

    @Test
    void cuatroDolaresConIncrementosA060(@TempDir Path dir) {
        TradeExecutor ex = executor(dir, true, new FakeGateway());
        for (double usdc : new double[]{500, 1_500, 3_000, 15_000, 50_000}) {
            ex.execute(buy("si", usdc, 59));
        }
        assertTrue(ex.spentFor("M") <= 4.0 + 1e-9);
        assertTrue(ex.spentFor("M") > 0);
    }

    // ---------------------------------------------------------------- tope por MERCADO (Si + No)
    @Test
    void siYNoDelMismoMercadoCompartenLos4Dolares(@TempDir Path dir) {
        FakeGateway gw = new FakeGateway();
        TradeExecutor ex = executor(dir, false, gw);
        ex.execute(buy("si", 20_000, 9));   // tramo de 4 $: compra 4 $ en Si
        ex.execute(buy("no", 20_000, 9));   // antes compraba otros 4 $ en No (8 $ en total)
        assertEquals(4.0, ex.spentFor("M"), 1e-9);
        assertEquals(1, gw.bought.size(), "solo una compra: " + gw.bought);
    }

    // ---------------------------------------------------------------- ordenes pendientes
    /**
     * El caso pedido: 3 $ gastados en Si + 1 $ pendiente en No = 0 $ disponibles. Si esa
     * orden acaba gastando 0,40 $ y se cancela el resto, vuelven a quedar 0,60 $.
     */
    @Test
    void lasPendientesReservanYLiberanAlCerrarse(@TempDir Path dir) {
        FakeGateway gw = new FakeGateway();
        TradeExecutor ex = executor(dir, false, gw);

        gw.buys.add(OrderGateway.Result.of("LLENADA", "o1", 30, 3.0));
        ex.execute(buy("si", 5_000, 9));                       // tramo de 3 $: gasta 3 $
        assertEquals(3.0, ex.spentFor("M"), 1e-9);

        gw.buys.add(OrderGateway.Result.of("PENDIENTE", "o2", 0, 0));
        ex.execute(buy("no", 15_000, 9));                      // tramo de 4 $: 1 $ en No, pendiente
        assertEquals(3.0, ex.spentFor("M"), 1e-9);
        assertEquals(1.0, ex.reservedForMarket("M"), 1e-9);

        gw.statusAnswer = OrderGateway.Result.of("PENDIENTE", "o2", 0, 0);
        int before = gw.bought.size();
        ex.execute(buy("si", 1_000, 9));                       // 4 - 3 - 1 = 0: no compra
        assertEquals(before, gw.bought.size());

        gw.statusAnswer = OrderGateway.Result.of("PARCIAL", "o2", 4, 0.40);
        ex.execute(buy("si", 1_000, 9));                       // ya cerrada: 4 - 3,40 = 0,60
        assertEquals(0.0, ex.reservedForMarket("M"), 1e-9);
        assertEquals(before + 1, gw.bought.size());
        assertTrue(gw.bought.get(gw.bought.size() - 1).endsWith(":0.60"), gw.bought.toString());
        assertEquals(4.0, ex.spentFor("M"), 1e-9);
    }

    @Test
    void unResultadoDesconocidoSigueReservado(@TempDir Path dir) {
        FakeGateway gw = new FakeGateway();
        TradeExecutor ex = executor(dir, false, gw);
        OrderGateway.Result unknown = OrderGateway.Result.of("DESCONOCIDO", "", 0, 0);
        gw.buys.add(unknown);
        ex.execute(buy("si", 20_000, 9));
        assertEquals(4.0, ex.reservedForMarket("M"), 1e-9);
        int before = gw.bought.size();
        ex.execute(buy("no", 20_000, 9));                      // no vuelve a gastar ese presupuesto
        assertEquals(before, gw.bought.size());
        TradeExecutor again = executor(dir, false, gw);        // y sobrevive a un reinicio
        assertEquals(4.0, again.reservedForMarket("M"), 1e-9);
    }

    @Test
    void elEstadoSobreviveAUnReinicio(@TempDir Path dir) {
        FakeGateway gw = new FakeGateway();
        TradeExecutor a = executor(dir, true, gw);
        a.execute(buy("si", 20_000, 9));
        assertEquals(4.0, a.spentFor("M"), 1e-9);
        TradeExecutor b = executor(dir, true, gw);
        assertEquals(4.0, b.spentFor("M"), 1e-9);
        b.execute(buy("si", 20_000, 9));
        assertEquals(4.0, b.spentFor("M"), 1e-9);
    }

    @Test
    void lasComprasDelExchangeV3VanPorV3(@TempDir Path dir) {
        FakeGateway gw = new FakeGateway();
        TradeExecutor ex = executor(dir, false, gw);
        ex.execute(new DetectedTrade("0xabc", "m", "pos", DetectedTrade.Side.YES, 9, 20_000, "0x1",
                DetectedTrade.EXCHANGE_V3));
        assertEquals(List.of("pos:4.00:V3"), gw.bought);
    }

    @Test
    void siElProcesoMuereAlEnviarLaReservaYaEstaEnDisco(@TempDir Path dir) {
        FakeGateway dies = new FakeGateway() {
            @Override
            public Result buy(String tokenId, double limitPrice, double amountUsdc, boolean v3) {
                throw new RuntimeException("el proceso muere aqui, con la orden ya enviada");
            }
        };
        TradeExecutor ex = executor(dir, false, dies);
        assertThrows(RuntimeException.class, () -> ex.execute(buy("si", 20_000, 9)));
        FakeGateway gw = new FakeGateway();
        TradeExecutor again = executor(dir, false, gw);           // "reinicio"
        assertEquals(4.0, again.reservedForMarket("M"), 1e-9);    // queda como DESCONOCIDO
        again.execute(buy("no", 20_000, 9));
        assertTrue(gw.bought.isEmpty(), "no reutiliza ese presupuesto: " + gw.bought);
    }

    @Test
    void siNoSePuedeGuardarLaReservaNoSeEnvia(@TempDir Path dir) {
        FakeGateway gw = new FakeGateway();
        BotConfig cfg = new BotConfig(null, List.of(), 5, 95, 0, false);
        TradeExecutor ex = new TradeExecutor(cfg, new TradeLogger(dir.resolve("log.csv").toFile()),
                dir.resolve("no-existe").resolve("estado.json").toFile(), gw, ONE_MARKET);
        ex.execute(buy("si", 20_000, 9));
        assertTrue(gw.bought.isEmpty());
        assertEquals(0.0, ex.reservedForMarket("M"), 1e-9);
    }

    @Test
    void unEstadoDeLaVersionAnteriorNoSeLeeComoVacio(@TempDir Path dir) throws Exception {
        // formato anterior: por token, sin "formato"
        Files.writeString(dir.resolve("estado.json"), "{\"123\": {\"their_total\": 25000, \"committed\": 4.0}}");
        assertThrows(IllegalStateException.class, () -> executor(dir, false, new FakeGateway()));
    }

    // ---------------------------------------------------------------- simulacion separada del modo real
    @Test
    void simulacionYRealUsanArchivosDistintos() {
        assertNotEquals(TradeExecutor.stateFileName(true), TradeExecutor.stateFileName(false));
        assertNotEquals(TradeExecutor.csvFileName(true), TradeExecutor.csvFileName(false));
    }

    @Test
    void unCsvDeOtraVersionNoSeMezcla(@TempDir Path dir) throws Exception {
        File old = dir.resolve("viejo.csv").toFile();
        Files.writeString(old.toPath(), "fecha,wallet_origen,token,precio_visto_cents\n");
        assertThrows(IllegalStateException.class, () -> new TradeLogger(old));
    }
}
