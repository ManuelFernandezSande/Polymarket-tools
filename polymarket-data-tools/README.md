# Polymarket Data Tools

Dos herramientas para investigar estrategias en Polymarket sin arriesgar dinero. Una recoge datos, la otra prueba ideas "en falso".

Ninguna de las dos necesita tus claves ni toca tu dinero: solo leen información pública. Lo peor que puede pasar es que se te llene un archivo de datos.

---

## El recolector (`collector.py`)

Imagina un meteorólogo que apunta la temperatura cada diez minutos para luego estudiar el clima. Esto hace lo mismo pero con los mercados de Polymarket: cada pocos segundos guarda los precios de cada mercado, y cuando un mercado termina, guarda también el historial completo de operaciones y quién ganó.

Con el tiempo acabas teniendo una base de datos con el precio, el volumen y el resultado de cientos de mercados. Eso es lo que necesitas para estudiar si una estrategia habría funcionado, con datos reales en vez de corazonadas.

Genera tres archivos:

- **`book_samples.csv`** — los precios de cada mercado tomados cada pocos segundos.
- **`trades.csv`** — todas las operaciones que ocurrieron en cada mercado, una a una.
- **`market_outcomes.csv`** — quién ganó cada mercado.

### Por qué es útil

Para hacer pruebas honestas necesitas saber **el precio real al que habrías comprado en cada momento**, no el último precio que apareció (que puede no estar disponible para ti). El recolector guarda justo eso. Y como apunta quién gana cada mercado, puedes medir de verdad cuántas veces habrías acertado.

---

## El simulador (`paper_trader.py`)

Esto prueba una estrategia "en falso": vigila los mercados en vivo, detecta cuándo apostaría según tus reglas, anota a qué precio habría entrado y, cuando el mercado termina, apunta si habría ganado o perdido. Pero **no apuesta de verdad**, no gasta nada.

Es el paso imprescindible antes de jugarte el dinero. Un estudio sobre datos pasados puede engañarte (es fácil encontrar patrones que solo funcionaron por casualidad). El simulador, en cambio, prueba la idea en vivo, con las condiciones reales del mercado en este momento. Si aquí no gana, en real tampoco.

La estrategia que trae de ejemplo es de "momentum": mira si el precio de un mercado se ha movido en una dirección y apuesta a que seguirá. Para probar otra idea, solo tienes que cambiar una función del código (`signal`).

Todo lo que decide queda apuntado en `paper_trades.csv`, con cuánto habría ganado o perdido en cada caso.

### Un truco útil

Puedes lanzar varios simuladores a la vez con distintas reglas (por ejemplo, uno más agresivo y otro más conservador) y comparar cuál habría funcionado mejor. Solo tienes que darles archivos de salida distintos.

---

## Puesta en marcha

**1. Descarga e instala lo necesario** (solo dos librerías de Python):

```bash
git clone https://github.com/ManuelFernandezSande/Polymarket-tools.git
cd Polymarket-tools/polymarket-data-tools
pip install -r requirements.txt
```

**2. Configura, si quieres** (es opcional; viene con valores por defecto razonables):

```bash
cp .env.example .env
```

Aquí puedes cambiar qué mercados vigilar o los parámetros del simulador.

**3. Lanza el recolector:**

```bash
python collector.py
```

Los datos se irán guardando en la carpeta `data/`.

**4. (Opcional) Lanza el simulador:**

```bash
python paper_trader.py
```

### Dejarlo funcionando solo

Para que sigan corriendo en un servidor sin tener la terminal abierta:

```bash
screen -dmS collector bash -lc "python collector.py"
screen -dmS paper     bash -lc "python paper_trader.py"
```

---

## Cosas a tener en cuenta

- **Si lo corres en un servidor en la nube**, Polymarket puede bloquear parte de las consultas (las del historial de operaciones), porque rechaza las IPs de centros de datos. Si ves que el archivo `trades.csv` se queda vacío, necesitarás un proxy residencial (hay servicios por unos 5 $/mes); se configura en el `.env`. Desde tu propio ordenador en casa no hace falta.
- **El simulador no es perfecto.** Da por hecho que tu orden se llena al precio que ve en ese instante. En la realidad, entre que ves el precio y tu orden llega, puede haberse movido un poco. Para medir ese desfase, lo ideal es comparar el simulador con un bot real funcionando a la vez.
- **A veces Polymarket tarda horas en confirmar oficialmente quién ganó** un mercado. Mientras tanto, se puede deducir el ganador mirando el último precio: si el "sí" cerró muy alto, ganó el sí.

---

## Hasta dónde puede crecer esto

Tal cual están, son herramientas sencillas, pero son una buena base para cosas más ambiciosas: alimentar un modelo de inteligencia artificial que prediga ganadores, montar un panel web con gráficas en vivo, recibir avisos al móvil cuando aparezca una oportunidad, o ampliar la recogida a otras plataformas parecidas (Kalshi, Manifold...). El código está pensado para que añadir esas piezas sea fácil.

---

## Licencia

MIT (ver [LICENSE](../LICENSE)). Cógelo y úsalo como quieras, sin garantías.
