# Polymarket Tools

<p align="center">
  <img src="./assets/chart.svg" alt="Polymarket Tools" width="100%">
</p>

Una colección de herramientas para operar e investigar en [Polymarket](https://polymarket.com), el mercado de predicciones donde la gente apuesta sobre si pasará o no algo (unas elecciones, el precio del Bitcoin, etc.).

Son tres proyectos independientes. Cada uno tiene su propia carpeta y su propio README con los detalles. Aquí va el resumen de qué hace cada uno:

## 📋 [polymarket-copy-bot](./polymarket-copy-bot)

Un bot que **vigila las apuestas de otras personas y las copia automáticamente**.

La idea es sencilla: hay cuentas en Polymarket que ganan dinero de forma consistente. En vez de intentar adivinar tú, el bot detecta cuándo una de esas cuentas hace una apuesta y hace la misma con tu dinero, al instante. Tú eliges a quién seguir. Es MUY IMPORTANTE seleccionar bien la cuenta a seguir. Este bot esta hecho para seguir cuentas que hacen buy-and-hold, es decir, compran las acciones y esperan al resultado de las apuestas, no venden las acciones cuando suben de precio, ni cuando las vende la cuenta.

Está hecho en Java (para vigilar) y Python (para apostar).

## 📊 [polymarket-data-tools](./polymarket-data-tools)

Dos herramientas para **investigar antes de arriesgar dinero**:

- Un **recolector** que va guardando los precios de los mercados cada pocos segundos, igual que un meteorólogo registra el tiempo. Con esos datos puedes estudiar patrones después.
- Un **simulador** que prueba una estrategia "en falso": detecta cuándo apostaría y apunta si habría ganado o perdido, pero sin gastar un céntimo real. Sirve para saber si una idea funciona de verdad antes de jugarte el dinero.

Ambas en Python.

## 🔍 [polymarket-arb-scanner](./polymarket-arb-scanner)

Un buscador de **"dinero gratis" matemático** (arbitraje). Importante aclarar que solo lo busca, no es un generador de dinero gratis; y cuando lo encuentra, suele ser a largo plazo y para ganar un porcentaje muy bajo del dinero invertido.

A veces, en una votación con varios candidatos, los precios se descuadran de tal forma que comprando un poquito de todos los resultados garantizas ganar pase lo que pase. Esta herramienta rastrea esos descuadres y mide cuánto duran, para saber si darían tiempo a aprovecharlos.

En Python.

---

## ⚠️ Importante

Esto es **dinero real** y conlleva **riesgo real**. Ninguna de estas herramientas garantiza ganancias; de hecho, la mayoría de "estrategias seguras" dejan de serlo en cuanto entran en juego las comisiones y la competencia de otros bots más rápidos.

Cada carpeta explica sus propios riesgos. Úsalo bajo tu responsabilidad, empieza siempre con cantidades pequeñas, y no metas dinero que no puedas perder.

Sin garantías. Licencia MIT (ver [LICENSE](./LICENSE)): cógelo, modifícalo y úsalo como quieras.
