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

NO ejecuta operaciones. Solo loguea las oportunidades, cuanto dinero cabe al
mejor precio y cuanto persisten.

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
MIN_MARGIN = float(os.environ.get("ARB_MIN_MARGIN", "0.03"))          # 3% por defecto
MAX_MARGIN_FILTER = float(os.environ.get("ARB_MAX_MARGIN_FILTER", "0.50"))
PERSISTENCE_TICKS = int(os.environ.get("ARB_PERSISTENCE_TICKS", "5"))
MAX_EVENTS = int(os.environ.get("ARB_MAX_EVENTS", "200"))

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


def ensure_csv():
    os.makedirs(DATA_DIR, exist_ok=True)
    if not os.path.exists(OUT):
        with open(OUT, "w", newline="") as f:
            csv.writer(f).writerow([
                "ts_detected", "event_slug", "event_title", "n_outcomes",
                "sum_asks", "margin_pct", "max_sets", "cost_usd", "profit_usd",
                "snapshot_secs", "persistence_secs",
                "min_sum_during_track", "max_sum_during_track", "end_date_passed",
            ])


def yes_price(market):
    try:
        outs = json.loads(market.get("outcomes") or "[]")
        prices = json.loads(market.get("outcomePrices") or "[]")
        yes_i = 0 if str(outs[0]).lower().startswith("y") else 1
        return float(prices[yes_i])
    except Exception:
        return None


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
    """
    if ev.get("negRisk") is not True:
        return None
    active = []
    for m in ev.get("markets") or []:
        if m.get("closed"):
            yp = yes_price(m)
            if yp is not None and yp > 0.5:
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


def best_ask_yes(market):
    """(precio, acciones disponibles) del mejor ask del YES, o None."""
    try:
        toks = json.loads(market.get("clobTokenIds") or "[]")
        outs = json.loads(market.get("outcomes") or "[]")
    except Exception:
        return None
    if len(toks) != 2 or len(outs) != 2:
        return None
    yes_i = 0 if str(outs[0]).lower().startswith("y") else 1
    yes_tok = str(toks[yes_i])
    book = get("https://clob.polymarket.com/book?token_id=" + yes_tok, timeout=8)
    if not book or not book.get("asks"):
        return None
    best = min(book["asks"], key=lambda x: float(x["price"]))
    return float(best["price"]), float(best["size"])


def snapshot(event, pool):
    """
    Suma de los mejores asks de todos los sub-mercados y cuantos "lotes completos"
    (1 accion de cada resultado) se pueden comprar a esos precios.
    Devuelve (suma, n, max_lotes, segundos_que_tardo) o (None, 0, 0, segundos).
    """
    t0 = time.time()
    asks = list(pool.map(best_ask_yes, event["markets"]))
    dt = time.time() - t0
    if any(a is None for a in asks):
        return None, 0, 0, dt
    s = sum(p for p, _ in asks)
    max_sets = min(size for _, size in asks)
    return s, len(asks), max_sets, dt


def end_date_passed(event):
    try:
        end = datetime.fromisoformat(event["end_date"].replace("Z", "+00:00"))
        return end < datetime.now(timezone.utc)
    except Exception:
        return False


def main():
    ensure_csv()
    log("ARB SCANNER iniciado | scan cada %ds | margin>=%.0f%%" % (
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
                s, n, max_sets, dt = snapshot(ev, pool)
                if s is None or n < 3:
                    continue
                if s >= (1.0 - MIN_MARGIN):
                    continue
                if s < (1.0 - MAX_MARGIN_FILTER):
                    continue
                margin_pct = (1.0 - s) * 100
                cost = max_sets * s
                profit = max_sets * (1.0 - s)
                passed = end_date_passed(ev)
                log("[ARB?] %s | n=%d sum=%.4f margin=%.2f%% | lotes=%.0f coste=$%.2f beneficio=$%.2f%s | %s" % (
                    ev["slug"], n, s, margin_pct, max_sets, cost, profit,
                    " | FECHA FIN YA PASADA" if passed else "", ev["title"]))
                t0 = time.time()
                min_s = s
                max_s = s
                last_alive = t0
                for _ in range(PERSISTENCE_TICKS):
                    time.sleep(1)
                    s2, _, _, _ = snapshot(ev, pool)
                    if s2 is None:
                        break
                    min_s = min(min_s, s2)
                    max_s = max(max_s, s2)
                    if s2 < (1.0 - MIN_MARGIN):
                        last_alive = time.time()
                persistence = last_alive - t0
                with open(OUT, "a", newline="") as f:
                    csv.writer(f).writerow([
                        datetime.now(timezone.utc).isoformat(timespec="seconds"),
                        ev["slug"], ev["title"], n,
                        round(s, 4), round(margin_pct, 2),
                        round(max_sets, 2), round(cost, 2), round(profit, 2),
                        round(dt, 1), round(persistence, 1),
                        round(min_s, 4), round(max_s, 4), passed,
                    ])
                log("  -> persistio %.1fs | min=%.4f max=%.4f | cada foto tarda %.1fs" % (
                    persistence, min_s, max_s, dt))
            time.sleep(SCAN_INTERVAL_SECS)
        except Exception as e:
            log("ciclo error: %s" % e)
            time.sleep(SCAN_INTERVAL_SECS)


if __name__ == "__main__":
    main()
