#!/usr/bin/env python3
"""
Polymarket data collector.

Para cada mercado vivo cuyo slug encaje con uno de los patrones configurados:
  1. Cada INTERVAL segundos, foto del top of book de cada resultado
     (mejor bid, mejor ask, tamano en el mejor ask) -> book_samples.csv
  2. Cuando el mercado cierra, descarga el historial COMPLETO de operaciones
     (Data API v2, paginada) -> trades.csv
  3. Cuando Polymarket publica la resolucion OFICIAL, apunta el ganador
     -> market_outcomes.csv. Nunca se deduce del precio.

Lo pendiente (operaciones y ganadores) se guarda en data/collector_pendientes.json:
sobrevive a reinicios. Un fallo de consulta se reintenta y se distingue en el log de
"cero operaciones".

Disenado para mercados binarios (UP/DOWN, YES/NO). Para N resultados, adapta el
bloque que elige los tokens.

Pensado para correr 24/7, p. ej. `screen -dmS collector python collector.py`.
"""
import csv
import json
import os
import time
from datetime import datetime, timezone

from dotenv import load_dotenv

import polyapi

load_dotenv()
load_dotenv(os.path.join(os.path.dirname(os.path.abspath(__file__)), ".env"))

# ============ Configuracion ============
DATA_DIR = os.environ.get("DATA_DIR", "./data")
INTERVAL = int(os.environ.get("COLLECTOR_INTERVAL_SECONDS", "10"))
WINDOW_LENGTH = int(os.environ.get("MARKET_WINDOW_SECONDS", "300"))   # 300 para mercados de 5 min
# Patrones de mercados. Formato: "etiqueta:prefijo_del_slug,..."
RAW_TARGETS = os.environ.get("MARKET_TARGETS", "btc:btc-updown-5m,eth:eth-updown-5m")
TARGETS = tuple(tuple(part.strip().split(":", 1)) for part in RAW_TARGETS.split(","))
GIVE_UP_HOURS = 48   # tras esto, lo pendiente se apunta como no conseguido

SAMPLES = os.path.join(DATA_DIR, "book_samples.csv")
OUTCOMES = os.path.join(DATA_DIR, "market_outcomes.csv")
TRADES = os.path.join(DATA_DIR, "trades.csv")
PENDING = os.path.join(DATA_DIR, "collector_pendientes.json")
LOG = os.path.join(DATA_DIR, "collector.log")

SAMPLE_COLS = ["ts", "asset", "slug", "secs_left", "up_bid", "up_ask", "up_ask_sz", "down_bid", "down_ask", "down_ask_sz"]
OUTCOME_COLS = ["slug", "asset", "end_ts", "winner", "fuente"]
TRADE_COLS = ["slug", "asset", "side", "ts", "secs_to_end", "price", "size", "trade_side"]


def log(msg):
    line = "%s %s" % (datetime.now(timezone.utc).isoformat(timespec="seconds"), msg)
    print(line, flush=True)
    try:
        with open(LOG, "a") as f:
            f.write(line + "\n")
    except OSError:
        pass


def ensure_csv(path, cols):
    if not os.path.exists(path):
        with open(path, "w", newline="") as f:
            csv.writer(f).writerow(cols)


def append_rows(path, rows):
    with open(path, "a", newline="") as f:
        csv.writer(f).writerows(rows)


def load_pending():
    try:
        with open(PENDING) as f:
            return json.load(f)
    except (FileNotFoundError, ValueError):
        return {}


def save_pending(p):
    tmp = PENDING + ".tmp"
    with open(tmp, "w") as f:
        json.dump(p, f)
    os.replace(tmp, PENDING)


def best_bid_ask(b):
    if not b:
        return (None, None, None)
    bids, asks = b.get("bids") or [], b.get("asks") or []
    bb = max((float(x["price"]) for x in bids), default=None)
    if asks:
        best = min(asks, key=lambda x: float(x["price"]))
        return (bb, float(best["price"]), float(best["size"]))
    return (bb, None, None)


def side_of(outcome_name):
    return "up" if outcome_name.lower().startswith(("up", "yes")) else "down"


def process_pending(pending, now):
    """Operaciones y ganador de los mercados cerrados. Devuelve True si cambio algo."""
    changed = False
    for slug, info in list(pending.items()):
        if now < info["end_ts"] + 120:
            continue
        age_h = (now - info["end_ts"]) / 3600
        # operaciones (una sola vez, completas)
        if not info.get("trades_done"):
            tr = polyapi.trades(info["cid"])
            if tr is None:
                if age_h > GIVE_UP_HOURS:
                    log("trades NO conseguidos %s tras %.0f h: se abandona" % (slug, age_h))
                    info["trades_done"] = True
                    changed = True
                else:
                    log("trades %s: la consulta fallo, se reintentara" % slug)
            else:
                rows = []
                for x in tr:
                    tok = str(x.get("token_id"))
                    side = info["sides"].get(tok, "?")
                    ts = x.get("timestamp")
                    rows.append([slug, info["asset"], side, ts, (info["end_ts"] - int(ts)) if ts else "",
                                 x.get("price"), x.get("size"), x.get("side")])
                append_rows(TRADES, rows)
                info["trades_done"] = True
                changed = True
                log("trades guardados %s n=%d%s" % (slug, len(rows), " (CERO operaciones)" if not rows else ""))
        # ganador oficial
        if not info.get("outcome_done"):
            idx = polyapi.resolution(info["cid"])
            if idx is not None:
                winner = side_of(info["outcomes"][idx])
                append_rows(OUTCOMES, [[slug, info["asset"], info["end_ts"], winner, "resolucion_oficial"]])
                info["outcome_done"] = True
                changed = True
            elif age_h > GIVE_UP_HOURS:
                append_rows(OUTCOMES, [[slug, info["asset"], info["end_ts"], "sin_resolver", "abandonado_%dh" % GIVE_UP_HOURS]])
                info["outcome_done"] = True
                changed = True
        if info.get("trades_done") and info.get("outcome_done"):
            del pending[slug]
            changed = True
    return changed


def main():
    os.makedirs(DATA_DIR, exist_ok=True)
    for path, cols in ((SAMPLES, SAMPLE_COLS), (OUTCOMES, OUTCOME_COLS), (TRADES, TRADE_COLS)):
        ensure_csv(path, cols)
    pending = load_pending()
    known = {}   # slug -> (up_tok, down_tok)
    log("collector arrancado | targets=%s window=%ds interval=%ds | pendientes recuperados: %d" % (
        TARGETS, WINDOW_LENGTH, INTERVAL, len(pending)))
    last_pending_check = 0
    while True:
        t0 = time.time()
        try:
            now = int(time.time())
            t_live = (now // WINDOW_LENGTH) * WINDOW_LENGTH
            for asset, pre in TARGETS:
                for T in (t_live, t_live - WINDOW_LENGTH):
                    slug, end_ts = "%s-%d" % (pre, T), T + WINDOW_LENGTH
                    if slug not in known:
                        m = polyapi.market_by_slug(slug)
                        bt = polyapi.binary_tokens(m) if m else None
                        if not bt:
                            continue
                        outs, toks = bt
                        up_i = 0 if side_of(outs[0]) == "up" else 1
                        known[slug] = (toks[up_i], toks[1 - up_i])
                        if slug not in pending and m.get("conditionId"):
                            pending[slug] = {"asset": asset, "end_ts": end_ts, "cid": m["conditionId"],
                                             "outcomes": outs, "sides": {t: side_of(o) for o, t in zip(outs, toks)}}
                            save_pending(pending)
                    up_t, dn_t = known[slug]
                    ub = best_bid_ask(polyapi.book(up_t))
                    db = best_bid_ask(polyapi.book(dn_t))
                    append_rows(SAMPLES, [[now, asset, slug, end_ts - now, ub[0], ub[1], ub[2], db[0], db[1], db[2]]])
            if now - last_pending_check >= 60:
                last_pending_check = now
                if process_pending(pending, now):
                    save_pending(pending)
            for slug in [s for s in known if s not in pending and int(s.rsplit("-", 1)[1]) < t_live - 2 * WINDOW_LENGTH]:
                del known[slug]
        except Exception as e:
            log("ciclo error: %s" % e)
        time.sleep(max(1, INTERVAL - (time.time() - t0)))


if __name__ == "__main__":
    main()
