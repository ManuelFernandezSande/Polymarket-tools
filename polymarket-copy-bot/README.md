# Polymarket Copy Bot

Un bot que vigila las compras de otras cuentas en Polymarket y las copia automáticamente, con un tope de gasto por mercado.

> **Estado: experimental.** La detección de compras está probada en modo simulación contra la blockchain real (detectó 14 de 14 compras en una prueba). El **envío de órdenes reales no se ha probado de extremo a extremo** en esta versión: la lógica de presupuesto, órdenes pendientes y ExchangeV3 está cubierta por pruebas con un Polymarket simulado, no con órdenes de verdad. Empieza siempre con `DRY_RUN=true` y después con importes mínimos.

## La idea

En Polymarket hay cuentas que ganan dinero de forma consistente. La apuesta de fondo de este bot es: en lugar de intentar acertar tú, copia a quien ya acierta.

El bot vigila la blockchain de Polygon, donde Polymarket registra todas las operaciones. En cuanto una de las cuentas que has elegido compra, el bot compra lo mismo, con un tamaño que tú controlas.

## Cómo está montado

```
Blockchain  →  Vigilante (Java)  →  Comprador (Python)  →  Polymarket
```

- **La parte que vigila** (Java) escucha los tres exchanges de Polymarket (el normal, el *Neg Risk* de los mercados de varios resultados y el *ExchangeV3*) y detecta cuándo una cuenta seguida compra.
- **La parte que compra** (Python, `place_order.py`) envía una orden **FAK** (*fill-and-kill*): compra lo que haya en el libro al precio límite o mejor y cancela el resto. Las compras detectadas en el ExchangeV3 se copian dirigiendo la orden a ese mismo exchange (`position_id` del SDK). En una muestra de 60 posiciones del ExchangeV3 (24-nov), la mitad no figuraban en la API de Polymarket que dice a qué mercado pertenece cada token, y parte de las que sí figuraban no tenían libro de órdenes. Esas compras no se copian: el bot las omite (`OMITIDA: mercado desconocido`) o `place_order.py` falla antes de enviar, sin gastar nada.

## Cuánto compra el bot

No copia el importe de la otra persona, que podría ser de miles de dólares. Ajusta el tamaño según lo que esa cuenta acumula en un mercado:

| Lo que lleva comprado la cuenta seguida | Tu total en ese mercado |
| :-- | :-- |
| 500 $ o más    | 1 $ |
| 2.000 $ o más  | 2 $ |
| 5.000 $ o más  | 3 $ |
| 20.000 $ o más | 4 $ |

- **El tope es de 4 $ por mercado, sumando «Sí» y «No».** Son tokens distintos, pero comparten presupuesto: si la cuenta seguida compra los dos lados, el bot no gasta 4 $ en cada uno, sino 4 $ en total.
- **Cuenta lo gastado y lo reservado.** Disponible = tope del tramo − gastado − reservado en órdenes pendientes. Por ejemplo, con 3 $ gastados en «Sí» y 1 $ pendiente en «No», quedan 0 $; si esa orden acaba gastando 0,40 $ y se cancela el resto, vuelven a quedar 0,60 $.
- **El mínimo de acciones nunca hace pasar del tope.** Polymarket exige un mínimo de acciones por orden (5 en la mayoría de mercados). Si a ese precio el mínimo cuesta más de lo que queda del tramo, el bot **no compra** y lo apunta como `OMITIDA`. Por ejemplo, a 0,60 $, 5 acciones cuestan 3 $: con 1 $ de tramo no compra; al llegar al tramo de 3 $ compra 3 $.
- **Solo cuenta lo pagado de verdad.** Si una orden no se llena (nadie vende a ese precio) o Polymarket la rechaza, el tramo sigue abierto y se intentará con la siguiente compra de la cuenta seguida.
- **Órdenes con resultado pendiente.** En algunos mercados Polymarket acepta la orden y da el resultado después (estado `delayed`). El bot reserva el importe entero, consulta la orden antes de cada nueva decisión y, cuando termina, suma lo pagado y libera el resto.
- **La reserva se guarda en disco antes de enviar** (si no se puede guardar, no se envía). Así, **si se pierde la respuesta** (corte de red, error del servidor, respuesta vacía o sin identificador de orden) **o el bot se cierra justo al enviar**, la orden pudo llegar: queda como `DESCONOCIDO` y su importe sigue reservado, también tras reiniciar. Tienes que revisarla a mano en Polymarket y, si no llegó, quitarla de `pending` en el archivo de estado.
- **Pagará como mucho 1 céntimo más** que el precio que pagó la cuenta seguida, y nunca más que `MAX_PRICE_CENTS`.
- **Si dos cuentas que sigues compran lo mismo**, se suma lo que llevan entre las dos (los tramos se alcanzan antes), pero el tope sigue siendo 4 $.
- **Recuerda lo acumulado y lo pendiente tras un reinicio** (archivo `estado_copybot.json`). La simulación usa archivos propios (`estado_copybot_simulacion.json` y `trades_log_simulacion.csv`), así que practicar en `DRY_RUN=true` no consume los tramos del modo real.

Los importes están en `BudgetPlanner.java`.

## Qué necesitas

- Java 17 o superior y Maven.
- Python 3.10 o superior.
- Para operar de verdad: una cuenta en Polymarket con saldo y sus claves de API (se generan con una utilidad incluida).
- Un acceso a la red Polygon (el plan gratuito de Alchemy sirve).

Polymarket limita el acceso según el país y desde algunas redes. Antes de operar, consulta sus [condiciones y restricciones](https://docs.polymarket.com/) para tu caso.

## Prueba rápida sin claves

```bash
git clone https://github.com/ManuelFernandezSande/Polymarket-tools.git
cd Polymarket-tools/polymarket-copy-bot
mvn package
java -jar target/polymarket-copy-bot-1.0.0.jar --test
```

`--test` simula, sin conexión y sin claves, una cuenta que va acumulando compras en un mercado y enseña qué compraría el bot en cada tramo. Escribe un CSV de ejemplo en una carpeta temporal y termina.

## Puesta en marcha

1. **Configura.** `cp .env.example .env` y rellena las wallets a copiar y tu acceso a Polygon. Deja `DRY_RUN=true`.
2. **Instala lo de Python.** `pip install -r requirements.txt`
3. **Arranca en modo prueba** (desde esta carpeta, porque el bot busca aquí `place_order.py` y el `.env`):
   ```bash
   java -jar target/polymarket-copy-bot-1.0.0.jar 2>&1 | tee -a bot.log
   ```
   Verás en la consola cada compra detectada y lo que el bot haría. Todo queda en `trades_log_simulacion.csv`.
4. **Para operar de verdad,** genera las claves de API si no las tienes:
   ```bash
   java -cp target/polymarket-copy-bot-1.0.0.jar com.polybot.tools.RegenerateApiKey
   ```
   Pega las tres líneas que imprime en tu `.env` (nunca en el código ni en un issue), rellena `PRIVATE_KEY` y `POLY_FUNDER_ADDRESS` y cambia a `DRY_RUN=false`. `DRY_RUN` solo admite `true` o `false`: con cualquier otro valor, el bot no arranca.

## Qué guarda `trades_log.csv`

Una fila por decisión, separando lo **solicitado** de lo **ejecutado**: mercado, token y exchange, precio visto y precio límite, lo que lleva la cuenta seguida en el mercado, el tope del tramo, el importe solicitado, el **estado** (`SIMULADA`, `LLENADA`, `PARCIAL`, `SIN_CONTRAPARTIDA`, `CANCELADA`, `PENDIENTE`, `DESCONOCIDO`, `ERROR` u `OMITIDA: motivo`), las acciones llenadas, lo **pagado** y el identificador de la orden. Una fila `PENDIENTE` no se reescribe al cerrarse la orden: el resultado final aparece en el log y en el archivo de estado.

Si tienes un `trades_log.csv` de una versión anterior, el bot no arranca para no mezclar columnas: renómbralo o muévelo. Lo mismo con un `estado_copybot.json` antiguo (contaba el presupuesto por token, no por mercado): el bot no lo lee como si estuviera vacío, sino que se niega a arrancar. Revisa en Polymarket lo que llevas gastado, aparta ese archivo y arranca de cero.

## Cómo elegir a quién copiar

Es lo más importante. Busca cuentas que:

- **Compran y esperan** al resultado, no las que entran y salen en segundos: cuando tu bot llegue, el precio ya habrá cambiado.
- **Ganan de forma consistente en relación a lo que mueven**, no por mover cantidades enormes (eso suele ser un creador de mercado).
- **Tienen historial de sobra**, no diez apuestas con suerte.

## Lo que este bot NO hace

- **No vende.** Si la cuenta seguida cierra su posición, el bot no lo copia.
- **No cobra las ganancias** automáticamente cuando un mercado se resuelve (se activa en tu cuenta de Polymarket).
- **No reintenta** una compra que no se llenó: espera a la siguiente compra de la cuenta seguida.

## Pruebas

```bash
mvn test                                   # presupuesto, DRY_RUN, estado tras reinicio, RPC oculto
python -m unittest discover -s tests       # place_order.py con un cliente simulado
```

## Aviso

Opera con dinero real y actúa sin preguntar. Empieza en modo prueba, luego con importes mínimos. Si vas a poner más, entiende el código antes. Sin garantías de ningún tipo.
