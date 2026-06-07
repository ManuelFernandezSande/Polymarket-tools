#!/usr/bin/env python3
"""
Polymarket arbitrage scanner.

Escanea en bucle los eventos activos de Polymarket que sean mutuamente
excluyentes (Polymarket los marca como negRisk:true) y suma los mejores asks
de YES de cada sub-mercado. Si la suma es menor que 1 hay arbitraje teorico:
comprar YES en TODOS los sub-mercados garantiza un payout de 1.00 (porque
exactamente uno gana) por un coste <1.00.

NO ejecuta operaciones. Solo loguea las oportunidades y mide cuanto persiste
cada una para saber si nuestra latencia llega a pillarlas.

Output (en DATA_DIR):
  arb_opps.csv      una fila por oportunidad detectada con su persistencia
  arb_scanner.log   trazas en tiempo real
"""
import csv
import json
import os
import time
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


# Frases que delatan mercados con outcomes ANIDADOS (no son mutuamente excluyentes).
# Ej: "above $X", "by Q3", "how high will price go" -> pueden cumplirse varias
# simultaneamente, asi que la suma <1 NO es arbitraje real.
NESTED_PATTERNS = (
    "above ", "below ", "before ", "by ", " or higher", " or lower",
    "at least ", "at most ", "more than ", "less than ",
    "reach ", "exceed ", "under ", "over ",
    "how high", "how low", "how much", "how many",
    "what will", "what price", "what level",
    "highest", "lowest", "minimum", "maximum",
)
# Frases que SI delatan un mercado de ganador-unico (mutuamente excluyente)
EXCLUSIVE_TRIGGERS = ("winner", "who wins", "which ", "who will win", "champion")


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
                "sum_asks", "margin_pct", "persistence_secs",
                "min_sum_during_track", "max_sum_during_track",
            ])


def is_mutually_exclusive(ev):
    """True solo si los outcomes son seguro mutuamente excluyentes."""
    if ev.get("negRisk") is True:
        return True
    title_lo = (ev.get("title") or "").lower()
    if any(p in title_lo for p in NESTED_PATTERNS):
        return False
    if any(t in title_lo for t in EXCLUSIVE_TRIGGERS):
        return True
    return False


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
            if not is_mutually_exclusive(ev):
                continue
            mks = ev.get("markets") or []
            mks = [m for m in mks if not m.get("closed") and m.get("active")]
            if len(mks) < 3:
                continue
            out.append({
                "slug": ev.get("slug"),
                "title": (ev.get("title") or "")[:80],
                "markets": mks,
            })
            if len(out) >= MAX_EVENTS:
                break
        offset += 100
        if len(d) < 100 or len(out) >= MAX_EVENTS:
            break
    return out


def best_ask_yes(market):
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
    return min(float(x["price"]) for x in book["asks"])


def sum_event_asks(event):
    s = 0.0
    n = 0
    for m in event["markets"]:
        a = best_ask_yes(m)
        if a is None:
            return None, 0
        s += a
        n += 1
    return s, n


def main():
    ensure_csv()
    log("ARB SCANNER iniciado | scan cada %ds | margin>=%.0f%%" % (
        SCAN_INTERVAL_SECS, MIN_MARGIN * 100))
    events = []
    last_events_refresh = 0
    while True:
        try:
            now = time.time()
            if now - last_events_refresh >= EVENTS_REFRESH_SECS or not events:
                events = fetch_events()
                last_events_refresh = now
                log("eventos cargados: %d" % len(events))
            for ev in events:
                s, n = sum_event_asks(ev)
                if s is None or n < 3:
                    continue
                if s >= (1.0 - MIN_MARGIN):
                    continue
                if s < (1.0 - MAX_MARGIN_FILTER):
                    continue
                margin_pct = (1.0 - s) * 100
                log("[ARB?] %s | n=%d sum=%.4f margin=%.2f%% | %s" % (
                    ev["slug"], n, s, margin_pct, ev["title"]))
                t0 = time.time()
                min_s = s
                max_s = s
                last_alive = t0
                for _ in range(PERSISTENCE_TICKS):
                    time.sleep(1)
                    s2, n2 = sum_event_asks(ev)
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
                        round(persistence, 1), round(min_s, 4), round(max_s, 4),
                    ])
                log("  -> persistio %.1fs | min=%.4f max=%.4f" % (persistence, min_s, max_s))
            time.sleep(SCAN_INTERVAL_SECS)
        except Exception as e:
            log("ciclo error: %s" % e)
            time.sleep(SCAN_INTERVAL_SECS)


if __name__ == "__main__":
    main()
