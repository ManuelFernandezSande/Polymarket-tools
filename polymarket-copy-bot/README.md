# Polymarket Copy Bot

Un bot que vigila las apuestas de otras cuentas en Polymarket y las copia automáticamente con tu dinero.

## La idea

En Polymarket hay cuentas que ganan dinero de forma consistente. La apuesta de fondo de este bot es: en lugar de intentar acertar tú, copia a quien ya acierta.

El bot se queda vigilando la blockchain de Polygon (donde Polymarket registra todas las operaciones). En cuanto una de las cuentas que tú has elegido hace una apuesta, el bot hace la misma en segundos, con un tamaño que tú controlas. Tú decides a quién seguir y cuánto poner.

## Cómo está montado

Son dos piezas trabajando juntas:

- **La parte que vigila** (en Java): escucha la blockchain en tiempo real y detecta cuándo una cuenta seguida apuesta.
- **La parte que apuesta** (en Python): cuando hay que copiar una operación, es la que de verdad coloca la orden en Polymarket.

```
Blockchain  →  Vigilante (Java)  →  Apostador (Python)  →  Polymarket
```

## Cuánto apuesta el bot

El bot no copia el importe exacto de la otra persona (que podría ser de miles de dólares). En vez de eso, ajusta el tamaño según la convicción que muestra la cuenta seguida: cuanto más dinero acumula ella en un mercado, más pones tú, pero con un tope.

Por defecto va así:

| Lo que lleva apostado la cuenta seguida | Lo que pones tú |
| :-- | :-- |
| 500 $ o más    | 1 $ |
| 2.000 $ o más  | 2 $ |
| 5.000 $ o más  | 3 $ |
| 20.000 $ o más | 4 $ |

El máximo por mercado son 4 $. Si dos cuentas que sigues apuestan a lo mismo, se suma lo que llevan apostado entre las dos, así que los umbrales se alcanzan antes (pero el tope de 4 $ sigue siendo el mismo). Todos estos números los puedes cambiar en el código (`TradeExecutor.java`) para ajustarlos a tu presupuesto.

Un matiz: Polymarket exige un mínimo de 5 acciones por orden. Si con el importe que toca salen menos de 5, el bot compra 5. Por ejemplo, a 60 céntimos, 5 acciones son 3 $, así que la orden de 1 $ acaba siendo de 3 $. Ten esto en cuenta al calcular tu presupuesto.

## Qué necesitas

- Java 17 o superior y Maven.
- Python 3.10 o superior.
- Una cuenta en Polymarket con saldo (USDC.e).
- Las claves de acceso a la API de Polymarket (se generan con una utilidad incluida).
- Un acceso a la red Polygon (Alchemy tiene un plan gratis que sirve).
- Solo si vas a dejarlo en un servidor en la nube: un proxy residencial (ver más abajo por qué). Desde tu propio PC en casa no hace falta.

## Puesta en marcha

**1. Descarga el proyecto y entra en la carpeta.**

```bash
git clone https://github.com/ManuelFernandezSande/Polymarket-tools.git
cd Polymarket-tools/polymarket-copy-bot
```

**2. Crea tu archivo de configuración.**

```bash
cp .env.example .env
```

Abre el `.env` y rellena tus datos: tu clave privada, tu dirección de Polymarket, las claves de la API, tu acceso a Polygon y, lo más importante, la lista de cuentas que quieres copiar. Déjalo en modo prueba (`DRY_RUN=true`) hasta que lo veas funcionar.

**3. Si no tienes las claves de la API**, genéralas:

```bash
mvn package
java -cp target/polymarket-copy-bot-1.0.0.jar com.polybot.tools.RegenerateApiKey
```

Copia lo que salga al `.env`.

**4. Instala lo que necesita Python.**

```bash
pip install py-clob-client-v2 python-dotenv httpx
```

**5. Compila y arranca.**

```bash
mvn package
java -jar target/polymarket-copy-bot-1.0.0.jar
```

Arráncalo desde esta carpeta, porque el bot busca `place_order.py` y el `.env` en la carpeta desde la que lo lanzas.

A partir de ahí verás en la consola todo lo que detecta y cada apuesta que hace (o que haría, si lo dejaste en modo prueba). Además, cada apuesta queda apuntada en `trades_log.csv`. Si quieres guardar también lo que sale por consola en un archivo:

```bash
java -jar target/polymarket-copy-bot-1.0.0.jar 2>&1 | tee -a bot.log
```

## Dejarlo funcionando solo

Las cuentas buenas apuestan a cualquier hora, así que lo suyo es dejar el bot corriendo en un servidor barato (una VM) las 24 horas. Aquí entra un detalle importante: **Polymarket bloquea las conexiones que vienen de servidores en la nube** (las IPs de los centros de datos como Hetzner, AWS, Google Cloud, etc., porque las asocia a bots). Desde tu casa no pasa nada, pero desde un servidor alquilado la conexión se rechaza.

La solución es un **"proxy residencial"**: un servicio que hace que tu servidor en la nube aparente conectarse desde una casa normal (hay opciones por unos 5 $/mes). No es nada turbio, es lo habitual para que un bot en la nube no parezca un bot. Si en vez de un servidor dejas el bot corriendo en tu propio ordenador, no necesitas nada de esto.

Para dejarlo en segundo plano en la VM:

```bash
screen -dmS bot bash -lc "cd ~/Polymarket-tools/polymarket-copy-bot && java -jar target/polymarket-copy-bot-1.0.0.jar 2>&1 | tee -a bot.log"
```

## Cómo elegir a quién copiar

Esto es lo más importante y donde se gana o se pierde. No vale copiar a cualquiera que vaya ganando. Lo que funciona es seguir a cuentas que:

- **Apuestan y esperan** (entran una vez y aguantan hasta que se resuelve), no a las que entran y salen en segundos. Si una cuenta opera tan rápido que el precio cambia en 2 segundos, cuando tu bot llegue a copiarla ya será tarde y solo pillarás sus malas jugadas.
- **Ganan de forma consistente en relación a lo que mueven**, no por mover cantidades astronómicas (eso suele ser un creador de mercado, no alguien con ventaja real).
- **Tienen historial de sobra**, no diez apuestas con suerte.

## Lo que este bot NO hace

- **No vende.** Si la cuenta que sigues cierra su posición, el bot no lo copia. Solo copia entradas.
- **No recoge las ganancias** automáticamente cuando un mercado se resuelve a tu favor (eso se hace activando una opcion en tu cuenta de polymarket).
- No tiene pantalla bonita ni gráficas: todo va a la consola y a `trades_log.csv`.

## Un par de detalles técnicos que conviene saber

- Polymarket cambió su sistema de órdenes a finales de abril de 2026 (CLOB V2). Por eso este bot usa la librería `py-clob-client-v2` y no la antigua, que ya no funciona, y vigila el contrato de exchange nuevo (los antiguos ya no tienen actividad).
- El proxy residencial solo hace falta si ejecutas el bot en un servidor en la nube (IP de centro de datos, que Polymarket rechaza). Desde tu propio PC en casa no necesitas ninguno. Aparte de esto, ten en cuenta que Polymarket no está disponible para residentes de EEUU por motivos legales.

## Aviso

Esto opera con dinero real y hace lo que detecta sin preguntar. Empieza siempre en modo prueba, luego con 5-10 $ hasta que te fíes. Si vas a poner más, entiende el código antes. Sin garantías de ningún tipo.
