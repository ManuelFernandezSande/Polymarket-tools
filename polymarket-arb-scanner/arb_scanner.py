#!/usr/bin/env python3
"""
Polymarket arbitrage scanner.

Escanea en bucle los eventos activos de Polymarket cuyos sub-mercados son
mutuamente excluyentes (Polymarket los marca como negRisk) y suma los mejores
asks de YES de cada sub-mercado. Si la suma es menor que 1 hay arbitraje
teorico: comprar YES en TODOS los sub-mercados garantiza un payout de 1.00
(porque exactamente uno gana) por un coste <1.00.

Solo se aceptan eventos en los que se pueden comprar TODOS los resultados
posibles. Se descartan los que tienen sub-mercados inactivos (por ejemplo, el
"Other" de las elecciones o candidatos aun sin nombre): si gana uno de esos,
no cobras nada, asi que la suma <1 no es arbitraje.

Para cada oportunidad calcula, recorriendo el libro de ordenes:
  - cuantos "lotes" (1 accion de cada resultado) se pueden comprar mientras
    cada lote extra siga dejando beneficio DESPUES de comisiones,
  - cuanto dinero hay que poner y cuanto se ganaria,
  - hasta cuando queda bloqueado el dinero y la rentabilidad anualizada,
  - y un veredicto: si se sostiene o no.

Comisiones: Polymarket cobra al que compra contra el libro (taker)
    comision = rate * (p * (1 - p)) ** exponent * acciones
con rate y exponent del feeSchedule de cada mercado. Formula comprobada con
fills reales en la blockchain (nov 2026). Se asume que la comision se paga en
USDC; si Polymarket la cambia, revisa fee_per_share().

NO ejecuta operaciones. Solo loguea y mide.

Output (en DATA_DIR):
  arb_opps.csv      una fila por oportunidad detectada
  arb_scanner.log   trazas en tiempo real
"""
import csv
import json
import os
import time
from concurrent.futures import ThreadPoolExecutor
from datetime import datetime, timezone

import requests
from dotenv import load_dotenv

load_dotenv()
load_dotenv(os.path.join(os.path.dirname(os.path.abspath(__file__)), ".env"))

# ===== Configuracion =====
DATA_DIR = os.environ.get("DATA_DIR", "./data")
OUT = os.path.join(DATA_DIR, "arb_opps.csv")
LOG = os.path.join(DATA_DIR, "arb_scanner.log")

EVENTS_REFRESH_SECS = int(os.environ.get("ARB_EVENTS_REFRESH_SECS", "300"))
SCAN_INTERVAL_SECS = int(os.environ.get("ARB_SCAN_INTERVAL_SECS", "2"))
# Descuadre bruto minimo (antes de comisiones) para analizar y apuntar un evento
MIN_MARGIN = float(os.environ.get("ARB_MIN_MARGIN", "0.02"))
MAX_MARGIN_FILTER = float(os.environ.get("ARB_MAX_MARGIN_FILTER", "0.50"))
PERSISTENCE_TICKS = int(os.environ.get("ARB_PERSISTENCE_TICKS", "5"))
MAX_EVENTS = int(os.environ.get("ARB_MAX_EVENTS", "200"))
# Minimo de acciones por orden que exige Polymarket
MIN_ORDER_SHARES = float(os.environ.get("ARB_MIN_ORDER_SHARES", "5"))

# Peticiones de libro en paralelo, para que la "foto" de precios sea casi simultanea
BOOK_WORKERS = 16


def log(m):
    line = "%s %s" % (datetime.now(timezone.utc).isoformat(timespec="seconds"), m)
    print(line, flush=True)
    try:
        open(LOG, "a").write(line + "\n")
    except Exception:
        pass


def get(url, timeout=15):
    try:
        r = requests.get(url, timeout=timeout)
        if r.status_code == 200:
            return r.json()
    except Exception as e:
        log("get fail %s: %s" % (url[:60], str(e)[:80]))
    return None


CSV_HEADER = [
    "ts_detected", "event_slug", "event_title", "n_outcomes",
    "sum_best_asks", "gross_margin_pct", "fees_per_set_best",
    "net_margin_pct_best", "max_sets", "cost_usd", "fees_usd", "net_profit_usd",
    "verdict", "end_date", "days_locked", "annualized_pct",
    "snapshot_secs", "persistence_secs", "persistence_closed", "min_net_per_set", "max_net_per_set",
]


def ensure_csv():
    """Crea el CSV o exige que tenga las columnas actuales (no mezcla versiones)."""
    os.makedirs(DATA_DIR, exist_ok=True)
    if os.path.exists(OUT) and os.path.getsize(OUT) > 0:
        with open(OUT, newline="") as f:
            if next(csv.reader(f), []) != list(CSV_HEADER):
                raise SystemExit("%s tiene otras columnas (version anterior?). Renombralo o muevelo." % OUT)
        return
    with open(OUT, "w", newline="") as f:
        csv.writer(f).writerow(CSV_HEADER)


def yes_index(market):
    outs = json.loads(market.get("outcomes") or "[]")
    return 0 if str(outs[0]).lower().startswith("y") else 1


def yes_price(market):
    try:
        prices = json.loads(market.get("outcomePrices") or "[]")
        return float(prices[yes_index(market)])
    except Exception:
        return None


def fee_params(market):
    """
    (rate, exponent) de la comision taker del mercado; (0, 1) si no cobra.
    None si el mercado cobra pero no publica la tarifa: comision DESCONOCIDA, que
    nunca se trata como cero (podria dar por rentable algo que no lo es).
    """
    if not market.get("feesEnabled"):
        return 0.0, 1.0
    fs = market.get("feeSchedule") or {}
    if fs.get("rate") is None:
        return None
    try:
        return float(fs["rate"]), float(fs.get("exponent", 1))
    except (TypeError, ValueError):
        return None


def fee_per_share(price, rate, exponent):
    return rate * (price * (1.0 - price)) ** exponent


def tradable_markets(ev):
    """
    Devuelve los sub-mercados a comprar si el evento es un arbitraje posible,
    o None si no lo es.

    - Tiene que ser negRisk (Polymarket garantiza que solo gana un resultado).
      Los titulos no sirven: "Which countries will X visit" parece de ganador
      unico y no lo es.
    - Ningun sub-mercado puede estar inactivo sin cerrar (el "Other" o los
      candidatos sin nombre): no se pueden comprar, y si gana uno de ellos
      perderias todo.
    - Si algun sub-mercado ya cerro con YES, el evento esta decidido.
    - Si un sub-mercado cerro y no se puede confirmar que acabo en NO (precio YES
      ausente o distinto de 0), falta un dato para afirmar que la cesta cubre todos
      los resultados: el evento se descarta.
    """
    if ev.get("negRisk") is not True:
        return None
    active = []
    for m in ev.get("markets") or []:
        if m.get("closed"):
            yp = yes_price(m)
            if yp is None or yp > 0.001:
                return None
            continue
        if not m.get("active"):
            return None
        active.append(m)
    if len(active) < 3:
        return None
    return active


def fetch_events():
    out = []
    offset = 0
    while True:
        u = ("https://gamma-api.polymarket.com/events"
             "?closed=false&active=true&limit=100&offset=%d" % offset)
        d = get(u)
        if not isinstance(d, list) or not d:
            break
        for ev in d:
            mks = tradable_markets(ev)
            if mks is None:
                continue
            out.append({
                "slug": ev.get("slug"),
                "title": (ev.get("title") or "")[:80],
                "end_date": ev.get("endDate") or "",
                "markets": mks,
            })
            if len(out) >= MAX_EVENTS:
                break
        offset += 100
        if len(d) < 100 or len(out) >= MAX_EVENTS:
            break
    return out


def yes_asks(market):
    """
    Niveles de venta del YES ordenados de mas barato a mas caro:
    [(precio, acciones), ...], o None si no hay libro.
    """
    try:
        toks = json.loads(market.get("clobTokenIds") or "[]")
        if len(toks) != 2:
            return None
        yes_tok = str(toks[yes_index(market)])
    except Exception:
        return None
    book = get("https://clob.polymarket.com/book?token_id=" + yes_tok, timeout=8)
    if not book or not book.get("asks"):
        return None
    levels = sorted((float(x["price"]), float(x["size"])) for x in book["asks"])
    return [lv for lv in levels if lv[1] > 0] or None


def snapshot(event, pool):
    """Libros de todos los sub-mercados, pedidos en paralelo. (libros, segundos)."""
    t0 = time.time()
    books = list(pool.map(yes_asks, event["markets"]))
    return books, time.time() - t0


def walk_books(books, fees):
    """
    Recorre los libros comprando lotes completos (1 accion de cada resultado)
    mientras cada lote adicional cueste menos de 1 $ incluyendo comisiones.
    Devuelve (lotes, coste_sin_comisiones, comisiones).
    """
    idx = [0] * len(books)
    left = [b[0][1] for b in books]
    sets = cost = fee_total = 0.0
    while True:
        prices = [books[i][idx[i]][0] for i in range(len(books))]
        unit_cost = sum(prices)
        unit_fee = sum(fee_per_share(p, *fees[i]) for i, p in enumerate(prices))
        if unit_cost + unit_fee >= 1.0:
            break
        q = min(left)
        sets += q
        cost += q * unit_cost
        fee_total += q * unit_fee
        exhausted = False
        for i in range(len(books)):
            left[i] -= q
            if left[i] <= 1e-9:
                idx[i] += 1
                if idx[i] >= len(books[i]):
                    exhausted = True
                else:
                    left[i] = books[i][idx[i]][1]
        if exhausted:
            break
    return sets, cost, fee_total


def end_info(event):
    """(fecha fin 'AAAA-MM-DD', dias hasta entonces o None)."""
    try:
        end = datetime.fromisoformat(event["end_date"].replace("Z", "+00:00"))
        days = (end - datetime.now(timezone.utc)).total_seconds() / 86400
        return end.date().isoformat(), days
    except Exception:
        return "", None


def analyze(event, books):
    """Calcula todo lo que se apunta de una oportunidad. None si no hay descuadre."""
    if any(b is None for b in books):
        return None
    best = [b[0][0] for b in books]
    s = sum(best)
    if s >= (1.0 - MIN_MARGIN) or s < (1.0 - MAX_MARGIN_FILTER):
        return None
    fees = [fee_params(m) for m in event["markets"]]
    end_date, days = end_info(event)
    unknown = sum(1 for f in fees if f is None)
    if unknown:
        return {
            "n": len(books), "sum": s, "gross_pct": (1 - s) * 100, "fee_best": None, "net_pct_best": None,
            "sets": 0.0, "cost": 0.0, "fees": 0.0, "net": 0.0,
            "verdict": "DATOS INSUFICIENTES: %d mercado(s) cobran comision sin publicar la tarifa" % unknown,
            "end_date": end_date, "days": days, "annual": None, "holds": False,
        }
    fee_best = sum(fee_per_share(p, *fees[i]) for i, p in enumerate(best))
    sets, cost, fee_total = walk_books(books, fees)
    net = sets - cost - fee_total

    if s + fee_best >= 1.0:
        verdict = "NO: se lo comen las comisiones"
    elif days is not None and days < 0:
        verdict = "DUDOSO: la fecha de fin ya paso (resolucion pendiente o en disputa)"
    elif sets < MIN_ORDER_SHARES:
        verdict = "NO: liquidez por debajo del minimo de %.0f acciones por orden" % MIN_ORDER_SHARES
    else:
        verdict = "SE SOSTIENE (si compras todo a la vez a estos precios)"

    annual = None
    if days and days > 0 and cost + fee_total > 0:
        annual = net / (cost + fee_total) * 365.0 / days * 100

    return {
        "n": len(books), "sum": s, "gross_pct": (1 - s) * 100,
        "fee_best": fee_best, "net_pct_best": (1 - s - fee_best) * 100,
        "sets": sets, "cost": cost, "fees": fee_total, "net": net,
        "verdict": verdict, "end_date": end_date, "days": days, "annual": annual,
        "holds": verdict.startswith("SE SOSTIENE"),
    }


def net_per_set(event, books):
    """Margen neto (con comisiones) del mejor lote en una foto, o None si falta un dato."""
    if any(b is None for b in books):
        return None
    fees = [fee_params(m) for m in event["markets"]]
    if any(f is None for f in fees):
        return None
    best = [b[0][0] for b in books]
    return 1.0 - sum(best) - sum(fee_per_share(p, *fees[i]) for i, p in enumerate(best))


def still_actionable(event, books):
    """
    Una foto de seguimiento sigue contando como aprovechable solo si el margen neto es
    positivo Y caben al menos MIN_ORDER_SHARES lotes rentables (la misma exigencia de
    liquidez que en la deteccion). Devuelve (aprovechable, neto_por_lote o None).
    """
    n = net_per_set(event, books)
    if n is None or n <= 0:
        return False, n
    fees = [fee_params(m) for m in event["markets"]]
    sets, _, _ = walk_books(books, fees)
    return sets >= MIN_ORDER_SHARES, n


def main():
    ensure_csv()
    log("ARB SCANNER iniciado | scan cada %ds | descuadre bruto >= %.0f%%" % (
        SCAN_INTERVAL_SECS, MIN_MARGIN * 100))
    events = []
    last_events_refresh = 0
    pool = ThreadPoolExecutor(max_workers=BOOK_WORKERS)
    while True:
        try:
            now = time.time()
            if now - last_events_refresh >= EVENTS_REFRESH_SECS or not events:
                events = fetch_events()
                last_events_refresh = now
                log("eventos cargados: %d" % len(events))
            for ev in events:
                ts_detected = datetime.now(timezone.utc).isoformat(timespec="milliseconds")
                books, dt = snapshot(ev, pool)
                a = analyze(ev, books)
                if a is None:
                    continue
                days_txt = ("%.0f dias" % a["days"]) if a["days"] is not None else "?"
                annual_txt = ("%.1f%%/ano" % a["annual"]) if a["annual"] is not None else "-"
                log("[ARB?] %s | %s" % (ev["slug"], ev["title"]))
                log("   n=%d suma=%.4f bruto=%.2f%% comision/lote=%s neto=%s" % (
                    a["n"], a["sum"], a["gross_pct"],
                    "?" if a["fee_best"] is None else "%.4f" % a["fee_best"],
                    "?" if a["net_pct_best"] is None else "%.2f%%" % a["net_pct_best"]))
                log("   cabe: %.0f lotes | pones $%.2f (+$%.2f comisiones) | ganas $%.2f" % (
                    a["sets"], a["cost"], a["fees"], a["net"]))
                log("   dinero bloqueado hasta %s (%s) | rentabilidad anualizada %s" % (
                    a["end_date"] or "?", days_txt, annual_txt))
                log("   VEREDICTO: %s" % a["verdict"])

                # Persistencia del margen NETO (comisiones incluidas): se mide desde la
                # deteccion hasta la primera foto en que deja de ser rentable O deja de
                # haber liquidez para una orden minima, y ahi se cierra (si vuelve despues,
                # no se suma). Solo si la oportunidad se sostiene.
                t0 = time.time()
                n0 = net_per_set(ev, books)
                min_n = max_n = n0
                persistence, closed = 0.0, False
                if a["holds"]:
                    for _ in range(PERSISTENCE_TICKS):
                        time.sleep(1)
                        b2, _ = snapshot(ev, pool)
                        ok, n2 = still_actionable(ev, b2)
                        if n2 is not None:
                            min_n, max_n = min(min_n, n2), max(max_n, n2)
                        if not ok:
                            closed = True
                            break
                        persistence = time.time() - t0
                fmt = lambda x: "" if x is None else round(x, 4)
                with open(OUT, "a", newline="") as f:
                    csv.writer(f).writerow([
                        ts_detected, ev["slug"], ev["title"], a["n"],
                        round(a["sum"], 4), round(a["gross_pct"], 2), fmt(a["fee_best"]),
                        "" if a["net_pct_best"] is None else round(a["net_pct_best"], 2),
                        round(a["sets"], 2), round(a["cost"], 2), round(a["fees"], 2), round(a["net"], 2),
                        a["verdict"], a["end_date"],
                        "" if a["days"] is None else round(a["days"], 1),
                        "" if a["annual"] is None else round(a["annual"], 1),
                        round(dt, 1), round(persistence, 1) if a["holds"] else "",
                        closed if a["holds"] else "", fmt(min_n), fmt(max_n),
                    ])
                if a["holds"]:
                    log("   margen neto vivo %.1fs%s | neto/lote min=%s max=%s | cada foto tarda %.1fs" % (
                        persistence, " (cerrado)" if closed else " (seguia vivo al acabar el seguimiento)",
                        fmt(min_n), fmt(max_n), dt))
            time.sleep(SCAN_INTERVAL_SECS)
        except Exception as e:
            log("ciclo error: %s" % e)
            time.sleep(SCAN_INTERVAL_SECS)


if __name__ == "__main__":
    main()
