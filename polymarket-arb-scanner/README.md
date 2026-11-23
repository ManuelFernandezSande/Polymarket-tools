# Polymarket Arb Scanner

Un buscador de arbitrajes en Polymarket: momentos en que comprar todos los resultados de una votación cuesta menos de lo que paga el ganador. No apuesta: encuentra las oportunidades, calcula si sobreviven a las comisiones y cuánto dinero cabe, y mide cuánto duran. En las pruebas reales, casi nunca sobrevivieron a las comisiones (ver más abajo).

## Qué es esto del arbitraje

Imagina una votación con varios candidatos donde solo puede ganar uno. En Polymarket cada candidato tiene su propio mini-mercado de "¿ganará este? sí / no".

Como solo gana uno, si sumas el precio del "sí" de todos los candidatos, debería dar más o menos 1 (el 100% de las probabilidades repartidas). Pero a veces, porque la gente compra cada candidato por su lado y nadie cuadra las cuentas, esa suma baja a, digamos, 0,95.

Cuando eso pasa, hay una jugada redonda: compras un poco del "sí" de **todos** los candidatos. Te gastas 0,95, y como uno de ellos va a ganar sí o sí, ese te paga 1. Ganas la diferencia **pase lo que pase**, sin adivinar nada.

Ahora bien, en muchos mercados Polymarket cobra comisión al que compra al precio que hay en el libro. La fórmula es `tasa × p × (1 − p) × acciones`, donde la tasa la fija cada mercado (por ejemplo, 5%). Como hay que comprar **todos** los candidatos, se paga comisión en cada uno, y eso suele comerse un descuadre del 3–4%. El programa lo calcula por ti (ver abajo).

## Qué hace el programa

Cada pocos segundos:

1. Pide a Polymarket la lista de votaciones activas.
2. Se queda solo con las de "un único ganador" (elecciones, campeonatos...) y descarta las que parecen oportunidades pero no lo son (ahora lo explico).
3. Suma los precios de cada una.
4. Si la suma está por debajo de 1 (por defecto, un 2% o más), la analiza y te dice:
   - **Si se sostiene o no**, ya descontadas las comisiones de cada candidato.
   - **Cuánto dinero puedes meter.** Recorre la lista de órdenes de venta de cada candidato y sigue "comprando" lotes (una acción de cada candidato) mientras cada lote extra siga dejando beneficio después de comisiones. Así sabes cuánto cabe de verdad, no solo al mejor precio.
   - **Cuánto ganarías** en dólares.
   - **Hasta cuándo queda bloqueado el dinero** (la fecha en que se resuelve la votación) y la **rentabilidad anualizada**, para que puedas compararlo con dejar el dinero en otro sitio.
5. Si se sostiene, sigue mirándolo unos segundos y mide **cuánto tiempo sigue siendo rentable después de comisiones**: el intervalo empieza en la detección y se cierra en la primera foto en que deja de ser rentable (si luego reaparece, no se suma).

Un ejemplo de lo que escribe:

```
[ARB?] uk-annual-inflation-in-2026 | U.K. Annual Inflation 2026
   n=9 suma=0.9730 bruto=2.70% comision/lote=0.0330 neto=-0.60%
   cabe: 0 lotes | pones $0.00 (+$0.00 comisiones) | ganas $0.00
   dinero bloqueado hasta 2027-01-21 (64 dias) | rentabilidad anualizada -
   VEREDICTO: NO: se lo comen las comisiones
```

Los veredictos posibles son: **se sostiene**, **se lo comen las comisiones**, **no hay liquidez** (menos de las 5 acciones mínimas que exige Polymarket por orden), **dudoso** (la fecha de fin ya pasó y la votación sigue sin resolverse, señal de que hay algún lío) y **datos insuficientes** (algún mercado cobra comisión pero no publica su tarifa: no se puede afirmar que deje beneficio, y nunca se supone que la comisión es cero).

Tampoco se analizan votaciones en las que algún resultado ya cerró sin que se pueda confirmar que acabó en "no": faltaría un dato para asegurar que la cesta cubre todos los resultados.

Todo lo que encuentra lo guarda en `arb_opps.csv`.

## Cuidado con las falsas oportunidades

No todos los mercados con varios resultados valen. Hay muchos que parecen una oportunidad pero no lo son, por ejemplo:

- "¿El precio cerrará por encima de 5? ¿Por encima de 10? ¿Por encima de 15?" — Aquí pueden ganar varios a la vez (si pasa de 15, también pasó de 10 y de 5). La suma baja de 1 de forma normal, no es ninguna ganga.
- "¿Lanzará el producto antes de marzo? ¿Antes de junio? ¿Antes de septiembre?" — Lo mismo.

La primera versión de este programa, sin filtro, encontró **1.197 "oportunidades" en una hora**, casi todas falsas de este tipo. Por eso ahora filtra y se queda solo con las votaciones donde de verdad gana uno solo (las que la propia Polymarket marca así; fiarse del título no basta: "¿Qué países visitará Trump?" suena a ganador único y no lo es).

Hay una trampa más sutil: **el resultado "Otro"**. Muchas votaciones (elecciones, por ejemplo) tienen un "Otro" o candidatos aún sin nombre que no se pueden comprar. Si sumas solo los candidatos con nombre, la suma sale por debajo de 1, pero no es un regalo: ese hueco es lo que vale que gane alguien que no está en la lista, y si pasa, pierdes todo. El programa descarta estas votaciones.

## Lo que descubrí usándolo (importante)

Lo monté con la esperanza de encontrar dinero fácil. La realidad fue menos bonita y conviene que la sepas antes de ilusionarte:

**Encontrar la oportunidad es la parte fácil. Aprovecharla es donde se pierde casi todo el dinero teórico.** Estos son los problemas reales:

- **Te quedas a medias.** Tienes que comprar todos los candidatos a la vez. Si compras unos y los otros se te escapan, ya no tienes la jugada segura, tienes una apuesta normal.
- **El precio que ves no es el que pagas.** Para cuando tu orden llega, puede haber cambiado.
- **Poca cantidad disponible.** Muchas veces solo puedes comprar por valor de unos pocos dólares antes de que el precio se dispare.
- **El dinero se queda atascado meses.** Una votación electoral no se resuelve hasta el día de las elecciones. Tu dinero queda inmovilizado hasta entonces.
- **Si la oportunidad es enorme, suele ser mentira.** Los descuadres muy grandes casi siempre son órdenes viejas que alguien dejó puestas y olvidó; cuando intentas aprovecharlas, ya no están.
- **Hay bots mucho más rápidos que tú.** Si una oportunidad fuera buena de verdad, probablemente otro la pille antes.

**Un ejemplo real** (dos pruebas de 15 minutos, noviembre de 2026, unas 145 votaciones vigiladas): solo aparecieron descuadres en las votaciones de inflación anual del Reino Unido y de Sudáfrica, que cubren todos los resultados posibles. En la primera prueba la suma del Reino Unido llegó a 0,95–0,96: descontando la comisión de comprar los 9 tramos (unos 0,033 $ por lote), quedaban entre 0,4 y 1,5 céntimos por lote, y solo cabían entre 12 y 20 lotes al mejor precio, o sea, **unos 0,05–0,20 $ de beneficio** con el dinero bloqueado dos meses. En la segunda prueba, las 9 veces que saltó (suma 0,973–0,976) el veredicto fue siempre el mismo: **se lo comen las comisiones**. Es decir: el arbitraje aparece, pero casi nunca sobrevive a las comisiones, y cuando sobrevive son céntimos.

Por eso este programa solo **mira y mide**, no apuesta. La idea es que recojas datos unos días y decidas con cifras en la mano si de verdad hay algo aprovechable o no.

## Puesta en marcha

```bash
git clone https://github.com/ManuelFernandezSande/Polymarket-tools.git
cd Polymarket-tools/polymarket-arb-scanner
pip install -r requirements.txt
python arb_scanner.py
```

Para dejarlo corriendo solo en un servidor:

```bash
screen -dmS arb bash -lc "python arb_scanner.py"
```

## Cómo leer los resultados

Después de un día, mira el archivo `arb_opps.csv` y fíjate en:

- **Cuántas salen con veredicto "se sostiene".** El resto no vale.
- **Cuánto se gana en ellas** (`net_profit_usd`) y **cuánto dinero cabe** (`cost_usd`). Si son céntimos, no compensa el esfuerzo.
- **Cuánto tiempo queda bloqueado el dinero** (`days_locked`) y la **rentabilidad anualizada** (`annualized_pct`). Un 2% en dos años es peor que una cuenta remunerada.
- **Cuánto duran** (`persistence_secs`, con margen neto) y si el seguimiento terminó porque la oportunidad se cerró (`persistence_closed`). Si desaparecen en menos de dos segundos, tu conexión no llegará a tiempo. `ts_detected` es la hora de la primera detección.

Una limitación: el cálculo supone que compras todo a la vez a los precios de ese instante. En la realidad los precios se mueven mientras envías las órdenes, así que tómalo como el máximo teórico.

Si ves bastantes oportunidades con buen margen y que duran lo suficiente, quizá merezca la pena dar el paso de construir un programa que apueste de verdad. Si no, mejor dedicar el esfuerzo a otra cosa.

## Pruebas

```bash
python -m unittest discover -s tests
```

Comprueban, sin conexión, que una comisión desconocida da "datos insuficientes", que se descartan las votaciones con un resultado cerrado sin confirmar, el margen neto por lote y el recorrido del libro.

## Aviso

Lo que este buscador encuentra **no es lo que ganarías de verdad**. Entre la teoría y la práctica se suele esfumar la mitad o más del beneficio por todo lo explicado arriba. Si algún día pasas a apostar de verdad, empieza con cantidades mínimas. Sin garantías.
