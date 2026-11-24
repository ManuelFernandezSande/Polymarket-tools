# Polymarket Tools

<p align="center">
  <img src="./assets/chart.svg" alt="Polymarket Tools" width="100%">
</p>

Tres herramientas para investigar y operar en [Polymarket](https://polymarket.com), el mercado de predicciones donde la gente apuesta sobre si pasará o no algo (unas elecciones, el precio del Bitcoin, etc.).

| Herramienta | Qué hace | ¿Necesita claves? | Qué produce |
| :-- | :-- | :-- | :-- |
| [**Arb scanner**](./polymarket-arb-scanner) | Busca votaciones en las que comprar todos los resultados cuesta menos de lo que paga el ganador, y calcula si sobrevive a las comisiones | No | `arb_opps.csv`: margen bruto y neto, dinero que cabe, días bloqueado y veredicto |
| [**Data tools**](./polymarket-data-tools) | Recoge precios, operaciones y ganadores oficiales, y prueba estrategias "en falso" | No | `book_samples.csv`, `trades.csv`, `market_outcomes.csv`, `paper_trades.csv` |
| [**Copy bot**](./polymarket-copy-bot) | **Experimental.** Copia las compras de las cuentas que elijas, con un tope de 4 $ por mercado (sumando «Sí» y «No») | Solo para operar de verdad (`--test` funciona sin claves) | `trades_log.csv`: lo solicitado y lo ejecutado |

Cada carpeta tiene su propio README con los detalles.

## 🔍 Arb scanner: el ejemplo que explica para qué sirve

En una votación con varios candidatos solo gana uno, así que comprar una acción de cada candidato paga 1 $ pase lo que pase. Si la suma de los precios baja de 1 $, parece dinero regalado. El escáner busca esos descuadres y responde a lo que importa: **¿queda beneficio después de pagar la comisión de cada compra, cuánto dinero cabe y cuánto tiempo?**

En pruebas reales de noviembre de 2026, con unas 145 votaciones vigiladas, solo aparecieron descuadres en las de inflación anual del Reino Unido y de Sudáfrica. En una prueba quedaban entre 0,4 y 1,5 céntimos por lote tras comisiones, con 12–20 lotes disponibles (unos 0,05–0,20 $ de beneficio y el dinero bloqueado dos meses). En otra, las 9 veces que saltó el veredicto fue **"se lo comen las comisiones"**. El arbitraje aparece, pero casi nunca sobrevive.

## 📊 Data tools

- Un **recolector** que guarda los precios de los mercados cada pocos segundos, todas sus operaciones y el ganador según la **resolución oficial** (nunca deducido del precio).
- Un **simulador** que prueba una estrategia "en falso": simula la compra recorriendo el libro de órdenes, con la comisión real del mercado, y espera a la resolución oficial para apuntar el resultado.

## 📋 Copy bot

Vigila la blockchain y, cuando una de las cuentas que sigues compra, compra lo mismo con un tamaño que tú controlas (de 1 $ a 4 $ por mercado según cuánto meta esa cuenta). Está pensado para seguir cuentas que compran y esperan al resultado: no copia ventas. **El envío de órdenes reales no se ha probado de extremo a extremo en esta versión:** empieza en modo prueba.

Java para vigilar, Python para comprar.

## Pruebas

Cada herramienta tiene pruebas que no necesitan claves ni conexión, y GitHub las ejecuta en cada cambio (`.github/workflows/tests.yml`):

```bash
cd polymarket-copy-bot && mvn test && python -m unittest discover -s tests
cd polymarket-data-tools && python -m unittest discover -s tests
cd polymarket-arb-scanner && python -m unittest discover -s tests
```

---

## ⚠️ Importante

Esto es **dinero real** y conlleva **riesgo real**. Ninguna de estas herramientas garantiza ganancias; la mayoría de "estrategias seguras" dejan de serlo en cuanto entran en juego las comisiones y la competencia de otros bots más rápidos.

Polymarket limita el acceso según el país y la red: consulta sus [condiciones y restricciones](https://docs.polymarket.com/) antes de usarlo. Cada carpeta explica sus propios riesgos. Empieza siempre con cantidades pequeñas y no metas dinero que no puedas perder.

Sin garantías. Licencia MIT (ver [LICENSE](./LICENSE)).
