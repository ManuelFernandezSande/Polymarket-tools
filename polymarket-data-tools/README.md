# Polymarket Data Tools

Dos herramientas para investigar estrategias en Polymarket sin arriesgar dinero. Una recoge datos, la otra prueba ideas "en falso".

Ninguna de las dos necesita tus claves ni toca tu dinero: solo leen información pública. Lo peor que puede pasar es que se te llene un archivo de datos.

---

## El recolector (`collector.py`)

Imagina un meteorólogo que apunta la temperatura cada diez minutos para luego estudiar el clima. Esto hace lo mismo pero con los mercados de Polymarket: cada pocos segundos guarda los precios de cada mercado, y cuando un mercado termina, guarda también el historial completo de operaciones (API de datos v2 de Polymarket, recorriendo todas las páginas) y quién ganó según la **resolución oficial**.

Con el tiempo acabas teniendo una base de datos con el precio, el volumen y el resultado de cientos de mercados. Eso es lo que necesitas para estudiar si una estrategia habría funcionado, con datos reales en vez de corazonadas.

Genera tres archivos:

- **`book_samples.csv`** — los precios de cada mercado tomados cada pocos segundos.
- **`trades.csv`** — todas las operaciones que ocurrieron en cada mercado, una a una.
- **`market_outcomes.csv`** — quién ganó cada mercado, solo cuando Polymarket publica la resolución oficial.

Lo que está pendiente (operaciones por descargar y ganadores por confirmar) se guarda en `data/collector_pendientes.json`, así que un reinicio no pierde nada. En el log se distingue un mercado con **cero operaciones** de una **consulta que falló** (que se reintenta).

### Por qué es útil

Para hacer pruebas honestas necesitas saber **el precio real al que habrías comprado en cada momento**, no el último precio que apareció (que puede no estar disponible para ti). El recolector guarda justo eso. Y como apunta quién gana cada mercado, puedes medir de verdad cuántas veces habrías acertado.

---

## El simulador (`paper_trader.py`)

Esto prueba una estrategia "en falso": vigila los mercados en vivo, detecta cuándo apostaría según tus reglas, simula la compra y, cuando Polymarket publica la resolución oficial, apunta si habría ganado o perdido. Pero **no apuesta de verdad**, no gasta nada.

La compra se simula como lo haría una orden real:

- **Recorre el libro de órdenes.** Si a 0,50 $ solo hay 2 acciones y la apuesta necesita 10, las otras 8 se pagan a los precios siguientes; si no hay bastantes, la compra queda parcial.
- **Usa la comisión real de cada mercado** (`tasa × p × (1 − p)` por acción). Si el mercado cobra pero no publica su tarifa, la fila queda como `comision_desconocida` y sin beneficio calculado.
- **Espera a la resolución oficial,** aunque reinicies (las decisiones pendientes se guardan en `data/paper_trades_pendientes.json`, o `<nombre de PAPER_OUT>_pendientes.json`). Si a las 48 h no la hay, la fila queda como `sin_resolver`.

Es el paso imprescindible antes de jugarte el dinero. Un estudio sobre datos pasados puede engañarte (es fácil encontrar patrones que solo funcionaron por casualidad). El simulador, en cambio, prueba la idea en vivo, con las condiciones reales del mercado en este momento. Si aquí no gana, en real tampoco.

La estrategia que trae de ejemplo es de "momentum": mira si el precio de un mercado se ha movido en una dirección y apuesta a que seguirá. Para probar otra idea, solo tienes que cambiar una función del código (`signal`).

Todo lo que decide queda apuntado en `paper_trades.csv`: acciones pedidas y conseguidas, precio medio, coste, comisión, ganador y beneficio neto.

### Un truco útil

Puedes lanzar varios simuladores a la vez con distintas reglas (por ejemplo, uno más agresivo y otro más conservador) y comparar cuál habría funcionado mejor. Solo tienes que darles archivos de salida distintos (`PAPER_OUT=agresiva.csv`, `PAPER_OUT=conservadora.csv`): cada uno guarda también sus propias decisiones pendientes y no se pisan.

Si actualizas desde una versión anterior y tienes CSV antiguos, el programa se niega a añadir filas con columnas distintas: renombra o mueve el CSV viejo.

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

- **Acceso:** Polymarket limita el acceso a sus servicios según el país y la red. Consulta sus [condiciones](https://docs.polymarket.com/) para tu caso.
- **El simulador no es perfecto.** Usa el libro tal como está en el instante de la decisión. En la realidad, entre que ves el precio y tu orden llega, puede haberse movido. Para medir ese desfase, lo ideal es comparar el simulador con un bot real funcionando a la vez.
- **El ganador nunca se deduce del precio.** Es tentador decir "si el sí cerró a 0,91, ganó el sí", pero un mercado abierto a 0,91 aún puede perder, y quedarse solo con los mercados que se resuelven rápido sesga la muestra a favor de los resultados esperados. En otro estudio, ese atajo convirtió una estrategia perdedora en un +5,6% aparente. Por eso aquí solo cuenta la resolución oficial.

---

## Hasta dónde puede crecer esto

Tal cual están, son herramientas sencillas, pero son una buena base para cosas más ambiciosas: alimentar un modelo de inteligencia artificial que prediga ganadores, montar un panel web con gráficas en vivo, recibir avisos al móvil cuando aparezca una oportunidad, o ampliar la recogida a otras plataformas parecidas (Kalshi, Manifold...). El código está pensado para que añadir esas piezas sea fácil.

---

## Pruebas

```bash
python -m unittest discover -s tests
```

Comprueban, sin conexión, la paginación de la API v2, que un fallo no se confunda con cero operaciones, el ganador oficial (y que un mercado abierto a 0,91 no tenga ganador), la comisión y el recorrido del libro, y que las decisiones pendientes sobrevivan a un reinicio.

---

## Licencia

MIT (ver [LICENSE](../LICENSE)). Cógelo y úsalo como quieras, sin garantías.
