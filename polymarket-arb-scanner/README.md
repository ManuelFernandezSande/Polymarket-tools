# Polymarket Arb Scanner

Un buscador de "dinero gratis" matemático en Polymarket. No apuesta: solo encuentra las oportunidades y mide cuánto duran, para saber si darían tiempo a aprovecharlas.

## Qué es esto del arbitraje

Imagina una votación con varios candidatos donde solo puede ganar uno. En Polymarket cada candidato tiene su propio mini-mercado de "¿ganará este? sí / no".

Como solo gana uno, si sumas el precio del "sí" de todos los candidatos, debería dar más o menos 1 (el 100% de las probabilidades repartidas). Pero a veces, porque la gente compra cada candidato por su lado y nadie cuadra las cuentas, esa suma baja a, digamos, 0,95.

Cuando eso pasa, hay una jugada redonda: compras un poco del "sí" de **todos** los candidatos. Te gastas 0,95, y como uno de ellos va a ganar sí o sí, ese te paga 1. Ganas la diferencia **pase lo que pase**, sin adivinar nada.

Ahora bien, Polymarket cobra comisión en algunos mercados, y su cuantía depende del mercado (compruébala antes de apostar). Por eso el programa solo apunta descuadres de más del 3% por defecto, y en la práctica la jugada solo merece la pena de verdad cuando el descuadre es bastante mayor que la comisión, digamos de más del 5%.

## Qué hace el programa

Cada pocos segundos:

1. Pide a Polymarket la lista de votaciones activas.
2. Se queda solo con las de "un único ganador" (elecciones, campeonatos...) y descarta las que parecen oportunidades pero no lo son (ahora lo explico).
3. Suma los precios de cada una.
4. Si la suma está lo bastante por debajo de 1, lo apunta junto con **cuánto dinero cabe** a ese precio (cuántos "lotes" de una acción de cada candidato hay a la venta) y el beneficio teórico. Y se queda mirándolo unos segundos para ver **cuánto tiempo dura** la oportunidad antes de desaparecer.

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

**Un ejemplo real** (prueba de 15 minutos, noviembre de 2026): de unas 145 votaciones vigiladas, solo una dio un arbitraje que aguanta el análisis: la inflación anual del Reino Unido en 2026, con 9 tramos que cubren todos los resultados posibles. La suma de precios estaba en 0,95–0,96. Pero a ese precio solo había entre 12 y 20 "lotes" a la venta: poner entre 11 y 19 $ para ganar entre 0,58 y 0,76 $, **antes de comisiones** (ese mercado las tiene activadas) y con el dinero bloqueado unos dos meses, hasta que salga el dato oficial. Es decir: el arbitraje existe, pero da céntimos.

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

- **Cuántas oportunidades aparecen al día.** Si son menos de cinco, no da para vivir de esto.
- **Cuántas tienen más de un 5% de margen.** Las que de verdad dejan beneficio después de comisiones.
- **Cuánto duran.** Si desaparecen en menos de dos segundos, tu conexión no llegará a tiempo.

Si ves bastantes oportunidades con buen margen y que duran lo suficiente, quizá merezca la pena dar el paso de construir un programa que apueste de verdad. Si no, mejor dedicar el esfuerzo a otra cosa.

## Aviso

Lo que este buscador encuentra **no es lo que ganarías de verdad**. Entre la teoría y la práctica se suele esfumar la mitad o más del beneficio por todo lo explicado arriba. Si algún día pasas a apostar de verdad, empieza con cantidades mínimas. Sin garantías.
