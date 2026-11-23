package com.polybot.executor;

/**
 * Decide cuanto comprar en cada mercado sin pasarse nunca del presupuesto.
 *
 * La cuenta seguida va acumulando dinero en un mercado (theirTotal). Segun el tramo
 * alcanzado, nuestro total objetivo es 1, 2, 3 o 4 $. Lo que ya hemos gastado de verdad
 * (committed) se resta, y solo se compra lo que falte.
 *
 * Polymarket exige un minimo de acciones por orden (5 en la mayoria de mercados). Si a
 * ese precio el minimo cuesta mas de lo que queda del tramo, NO se compra (antes se
 * subia la orden al minimo y el total podia llegar a 12 $ con un tope anunciado de 4 $).
 *
 * Clase sin dependencias: la cubren los tests de BudgetPlannerTest.
 */
public final class BudgetPlanner {

    /** Lo que lleva apostado la cuenta seguida en un mercado. */
    public static final double[] THRESHOLDS = {500, 2_000, 5_000, 20_000};
    /** Nuestro total objetivo al cruzar cada umbral. El ultimo es el tope por mercado. */
    public static final double[] TARGET_TOTALS = {1.0, 2.0, 3.0, 4.0};

    private BudgetPlanner() {
    }

    /** Total objetivo segun lo acumulado por la cuenta seguida (0 si no cruza ningun umbral). */
    public static double targetTotal(double theirTotalUsdc) {
        double target = 0;
        for (int i = 0; i < THRESHOLDS.length; i++) {
            if (theirTotalUsdc >= THRESHOLDS[i]) {
                target = TARGET_TOTALS[i];
            }
        }
        return target;
    }

    public static int thresholdsCrossed(double theirTotalUsdc) {
        int n = 0;
        for (double t : THRESHOLDS) {
            if (theirTotalUsdc >= t) n++;
        }
        return n;
    }

    /** Resultado de la planificacion de una orden. */
    public static final class Plan {
        public final double amountUsdc;   // importe a gastar (0 si no se compra)
        public final double shares;       // acciones aproximadas a ese precio limite
        public final String skipReason;   // null si se compra

        private Plan(double amountUsdc, double shares, String skipReason) {
            this.amountUsdc = amountUsdc;
            this.shares = shares;
            this.skipReason = skipReason;
        }

        public boolean buy() {
            return skipReason == null;
        }
    }

    /**
     * @param theirTotalUsdc  acumulado de la cuenta seguida en este mercado
     * @param committedUsdc   lo que ya hemos gastado de verdad en este mercado
     * @param limitPrice      precio maximo por accion (0-1)
     * @param minShares       minimo de acciones por orden del mercado
     */
    public static Plan plan(double theirTotalUsdc, double committedUsdc, double limitPrice, double minShares) {
        if (!(limitPrice > 0 && limitPrice < 1)) {
            return new Plan(0, 0, "precio limite fuera de rango");
        }
        double target = targetTotal(theirTotalUsdc);
        double remaining = round2down(target - committedUsdc);
        if (remaining < 0.01) {
            return new Plan(0, 0, target == 0 ? "no cruza ningun umbral" : "tramo ya cubierto");
        }
        double minCost = minShares * limitPrice;
        if (minCost > remaining + 1e-9) {
            return new Plan(0, 0, String.format(java.util.Locale.US,
                    "el minimo de %.0f acciones a %.2f cuesta %.2f $ y solo quedan %.2f $ del tramo",
                    minShares, limitPrice, minCost, remaining));
        }
        return new Plan(remaining, remaining / limitPrice, null);
    }

    /** Redondea hacia abajo a centimos: nunca gastar ni un centimo de mas. */
    static double round2down(double x) {
        return Math.floor(x * 100.0 + 1e-9) / 100.0;
    }
}
