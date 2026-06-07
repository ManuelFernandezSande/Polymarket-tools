#!/usr/bin/env python3
"""
Polymarket data collector.

Para cada mercado vivo cuyo slug encaje con uno de los patrones configurados:
  1. Cada INTERVAL segundos, foto del top of book de cada outcome
     (best bid, best ask, tamano en best ask) -> book_samples.csv
  2. Cuando el mercado cierra (>120s tras end), descarga el historial COMPLETO
     de trades del CLOB -> trades.csv (tick por tick)
  3. Cuando el oracle resuelve, escribe el winner -> market_outcomes.csv

Disenado para mercados binarios con 2 outcomes (UP/DOWN, YES/NO, etc.). Para
mercados con N outcomes (multi-categorial), adapta el bloque que escoge up_i / dn_i.

Pensado para correr 24/7 en `screen -dmS collector ...`.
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

# ============ Configuracion ============
DATA_DIR = os.environ.get("DATA_DIR", "./data")
INTERVAL = int(os.environ.get("COLLECTOR_INTERVAL_SECONDS", "10"))
WINDOW_LENGTH = int(os.environ.get("MARKET_WINDOW_SECONDS", "300"))   # ej. 300 para mercados 5-min
PROXY_URL = os.environ.get("PROXY_URL", "").strip()

# Lista de patrones de mercados a capturar. Formato: "asset_label:slug_prefix"
# Ejemplo: "btc:btc-updown-5m,eth:eth-updown-5m"
# Pon los que te interesen — el script intenta ambos mercados (vivo y previo)
# segun el reloj redondeado a WINDOW_LENGTH.
RAW_TARGETS = os.environ.get("MARKET_TARGETS",
                             "btc:btc-updown-5m,eth:eth-updown-5m")
TARGETS = tuple(tuple(part.strip().split(":", 1)) for part in RAW_TARGETS.split(","))

SAMPLES = os.path.join(DATA_DIR, "book_samples.csv")
OUTCOMES = os.path.join(DATA_DIR, "market_outcomes.csv")
TRADES = os.path.join(DATA_DIR, "trades.csv")
LOG = os.path.join(DATA_DIR, "collector.log")

SAMPLE_COLS = ["ts", "asset", "slug", "secs_left",
               "up_bid", "up_ask", "up_ask_sz",
               "down_bid", "down_ask", "down_ask_sz"]
OUTCOME_COLS = ["slug", "asset", "end_ts", "winner"]
TRADE_COLS = ["slug", "asset", "side", "ts", "secs_to_end", "price", "size", "trade_side"]


def log(msg):
    line = "%s %s" % (datetime.now(timezone.utc).isoformat(timespec="seconds"), msg)
    print(line, flush=True)
    try:
        with open(LOG, "a") as f:
            f.write(line + "\n")
    except Exception:
        pass


def get(url):
    """GET directo; reintenta por PROXY_URL si esta configurado."""
    try:
        r = requests.get(url, timeout=20)
        if r.status_code == 200:
            return r.json()
    except Exception:
        pass
    if PROXY_URL:
        try:
            r = requests.get(url, timeout=30, proxies={"http": PROXY_URL, "https": PROXY_URL})
            if r.status_code == 200:
                return r.json()
        except Exception as e:
            log("get fail %s : %s" % (url[:70], e))
    return None


def ensure_csv(path, cols):
    if not os.path.exists(path):
        with open(path, "w", newline="") as f:
            csv.writer(f).writerow(cols)


def append_rows(path, rows):
    with open(path, "a", newline="") as f:
        w = csv.writer(f)
        for r in rows:
            w.writerow(r)


def best_bid_ask(book):
    if not book:
        return (None, None, None)
    bids = book.get("bids") or []
    asks = book.get("asks") or []
    bb = max((float(x["price"]) for x in bids), default=None)
    if asks:
        best = min(asks, key=lambda x: float(x["price"]))
        return (bb, float(best["price"]), float(best["size"]))
    return (bb, None, None)


def market_by_slug(slug):
    d = get("https://gamma-api.polymarket.com/markets?slug=%s" % slug)
    if isinstance(d, list) and d:
        return d[0]
    return None


def main():
    os.makedirs(DATA_DIR, exist_ok=True)
    ensure_csv(SAMPLES, SAMPLE_COLS)
    ensure_csv(OUTCOMES, OUTCOME_COLS)
    ensure_csv(TRADES, TRADE_COLS)
    recorded = set()
    pending = {}
    market_info = {}
    trades_done = set()
    log("collector arrancado | targets=%s window=%ds interval=%ds" % (TARGETS, WINDOW_LENGTH, INTERVAL))

    while True:
        t0 = time.time()
        try:
            now = int(time.time())
            t_live = (now // WINDOW_LENGTH) * WINDOW_LENGTH
            targets_now = []
            for asset, pre in TARGETS:
                for T in (t_live, t_live - WINDOW_LENGTH):
                    targets_now.append((asset, "%s-%d" % (pre, T), T + WINDOW_LENGTH))

            for asset, slug, end_ts in targets_now:
                m = market_by_slug(slug)
                if not m:
                    continue
                try:
                    toks = json.loads(m.get("clobTokenIds") or "[]")
                    outs = json.loads(m.get("outcomes") or "[]")
                except Exception:
                    continue
                if len(toks) != 2 or len(outs) != 2:
                    continue
                up_i = 0 if str(outs[0]).lower().startswith("up") else 1
                dn_i = 1 - up_i
                market_info[slug] = {
                    "asset": asset, "cid": m.get("conditionId"),
                    "up_tok": str(toks[up_i]), "down_tok": str(toks[dn_i]),
                    "end_ts": end_ts,
                }
                if slug not in recorded:
                    pending[slug] = (asset, end_ts)
                ub = best_bid_ask(get("https://clob.polymarket.com/book?token_id=%s" % toks[up_i]))
                db = best_bid_ask(get("https://clob.polymarket.com/book?token_id=%s" % toks[dn_i]))
                append_rows(SAMPLES, [[now, asset, slug, end_ts - now,
                                       ub[0], ub[1], ub[2], db[0], db[1], db[2]]])

            # Trades historico de mercados ya cerrados (>=120s tras end)
            for slug, info in list(market_info.items()):
                if slug in trades_done:
                    continue
                if now - info["end_ts"] < 120:
                    continue
                cid = info["cid"]
                if not cid:
                    trades_done.add(slug)
                    continue
                tr = get("https://data-api.polymarket.com/trades?market=%s&limit=10000" % cid)
                if tr is None:
                    continue
                rows = []
                if isinstance(tr, list):
                    for x in tr:
                        atok = str(x.get("asset"))
                        side = "up" if atok == info["up_tok"] else "down" if atok == info["down_tok"] else "?"
                        tts = x.get("timestamp")
                        rows.append([slug, info["asset"], side, tts,
                                     (info["end_ts"] - tts) if tts else "",
                                     x.get("price"), x.get("size"), x.get("side")])
                append_rows(TRADES, rows)
                trades_done.add(slug)
                log("trades guardados %s n=%d" % (slug, len(rows)))

            # Winner (cuando el oracle resuelve)
            for slug in list(pending.keys()):
                asset, end_ts = pending[slug]
                if now - end_ts < 60:
                    continue
                m = market_by_slug(slug)
                if not m:
                    continue
                try:
                    prices = json.loads(m.get("outcomePrices") or "[]")
                    outs = json.loads(m.get("outcomes") or "[]")
                except Exception:
                    prices, outs = [], []
                if len(prices) == 2 and len(outs) == 2:
                    p0, p1 = float(prices[0]), float(prices[1])
                    if max(p0, p1) > 0.9:
                        win_i = 0 if p0 > p1 else 1
                        winner = "up" if str(outs[win_i]).lower().startswith("up") else "down"
                        append_rows(OUTCOMES, [[slug, asset, end_ts, winner]])
                        recorded.add(slug)
                        del pending[slug]
        except Exception as e:
            log("ciclo error: %s" % e)

        time.sleep(max(1, INTERVAL - (time.time() - t0)))


if __name__ == "__main__":
    main()
