package com.polybot.executor;

import com.polybot.config.BotConfig;
import com.polybot.logger.TradeLogger;
import com.polybot.model.DetectedTrade;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class BudgetPlannerTest {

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
        // a 0,60 $, 5 acciones cuestan 3 $: con 1 $ de tramo no se compra
        BudgetPlanner.Plan p = BudgetPlanner.plan(500, 0, 0.60, 5);
        assertFalse(p.buy());
        assertTrue(p.skipReason.contains("minimo"));
        // con 3 $ de tramo si
        p = BudgetPlanner.plan(5_000, 0, 0.60, 5);
        assertTrue(p.buy());
        assertEquals(3.0, p.amountUsdc, 1e-9);
    }

    @Test
    void soloCompraLoQueFalta() {
        BudgetPlanner.Plan p = BudgetPlanner.plan(20_000, 2.5, 0.10, 5);
        assertTrue(p.buy());
        assertEquals(1.5, p.amountUsdc, 1e-9);
        assertFalse(BudgetPlanner.plan(20_000, 4.0, 0.10, 5).buy());
    }

    /**
     * El caso de la revision: cuatro incrementos de 1 $ a 0,60 $ antes producian cuatro
     * ordenes de 3 $ (12 $). Ahora el total nunca pasa de 4 $.
     */
    @Test
    void nuncaPasaDe4DolaresPorMercado(@TempDir Path dir) {
        BotConfig cfg = new BotConfig(null, List.of(), 5, 95, 0, true);   // DRY_RUN
        TradeExecutor ex = new TradeExecutor(cfg, new TradeLogger(dir.resolve("log.csv").toFile()),
                dir.resolve("estado.json").toFile());
        double[] fills = {500, 1_500, 3_000, 15_000, 50_000};   // cruza los cuatro tramos y sigue
        for (double usdc : fills) {
            ex.execute(new DetectedTrade("0xabc", "m", "tok", DetectedTrade.Side.YES, 59, usdc, "0x1"));
        }
        double spent = ex.committedFor("tok");
        assertTrue(spent <= 4.0 + 1e-9, "gastado " + spent);
        assertTrue(spent > 0, "deberia haber comprado algo en el tramo de 3 $");
    }

    @Test
    void elEstadoSobreviveAUnReinicio(@TempDir Path dir) {
        BotConfig cfg = new BotConfig(null, List.of(), 5, 95, 0, true);
        File state = dir.resolve("estado.json").toFile();
        TradeLogger lg = new TradeLogger(dir.resolve("log.csv").toFile());
        TradeExecutor a = new TradeExecutor(cfg, lg, state);
        a.execute(new DetectedTrade("0xabc", "m", "tok", DetectedTrade.Side.YES, 9, 20_000, "0x1"));
        double spent = a.committedFor("tok");
        assertEquals(4.0, spent, 1e-9);
        TradeExecutor b = new TradeExecutor(cfg, lg, state);   // "reinicio"
        assertEquals(spent, b.committedFor("tok"), 1e-9);
        b.execute(new DetectedTrade("0xabc", "m", "tok", DetectedTrade.Side.YES, 9, 20_000, "0x2"));
        assertEquals(4.0, b.committedFor("tok"), 1e-9);   // no vuelve a gastar tras reiniciar
    }
}
