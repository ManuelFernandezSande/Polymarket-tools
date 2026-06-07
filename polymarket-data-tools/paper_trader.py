#!/usr/bin/env python3
"""
Polymarket paper trader (shadow bot).

NO envia ordenes reales. Sigue la misma logica que enviaria un bot real:
detecta una senal en cada mercado vivo, captura el ask en ese instante exacto
(lo que de verdad pagariamos), calcula el coste con el minimo de 5 shares del
CLOB, espera a que el mercado cierre y registra outcome + P&L hipotetico.

El objetivo es medir, en condiciones reales pero sin riesgo, si una estrategia
tiene edge antes de meter dinero. Es complementario a un backtest: el backtest
te dice "que habria pasado segun los datos guardados", el paper te dice
"que pasaria EN VIVO con la latencia y los precios de mercado de ahora".

La estrategia incluida por defecto es **momentum sobre mercados crypto 5-min**:
mira el precio del outcome UP al inicio del mercado, comparado con el precio a
secs_left=DECISION_SECS, y compra el lado que se ha movido si el cambio supera
MOMENTUM_THRESHOLD. Para usar otra estrategia, sustituye la funcion `signal()`.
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
OUT = os.path.join(DATA_DIR, os.environ.get("PAPER_OUT", "paper_trades.csv"))
LOG = os.path.join(DATA_DIR, os.environ.get("PAPER_LOG", "paper.log"))

BET_USDC = float(os.environ.get("PAPER_BET_USDC", "5.00"))
DECISION_SECS = int(os.environ.get("PAPER_DECISION_SECS", "115"))
DECISION_WINDOW = (DECISION_SECS - 15, DECISION_SECS + 15)
MOMENTUM_THRESHOLD = float(os.environ.get("PAPER_MOMENTUM_THRESHOLD", "0.03"))
FEE_TAKER = float(os.environ.get("PAPER_FEE_TAKER", "0.03"))
LOOP_INTERVAL = int(os.environ.get("PAPER_LOOP_INTERVAL", "3"))
WINDOW_LENGTH = int(os.environ.get("MARKET_WINDOW_SECONDS", "300"))
ASSET_PREFIX = os.environ.get("PAPER_ASSET_PREFIX", "eth-updown-5m")
MIN_SHARES = float(os.environ.get("PAPER_MIN_SHARES", "5"))   # regla del CLOB


def log(m):
    line = "%s %s" % (datetime.now(timezone.utc).isoformat(timespec="seconds"), m)
    print(line, flush=True)
    try:
        open(LOG, "a").write(line + "\n")
    except Exception:
        pass


def ensure_csv():
    os.makedirs(DATA_DIR, exist_ok=True)
    if not os.path.exists(OUT):
        with open(OUT, "w", newline="") as f:
            csv.writer(f).writerow([
                "ts_iso", "slug", "end_ts", "p_init", "p_decision", "change",
                "signal_side", "ask_observed", "size_shares", "cost_paid",
                "status_at_decision", "winner", "net_usdc",
            ])


def get(url):
    try:
        r = requests.get(url, timeout=10)
        if r.status_code == 200:
            return r.json()
    except Exception:
        pass
    return None


def market_info(slug):
    d = get("https://gamma-api.polymarket.com/markets?slug=" + slug)
    if isinstance(d, list) and d:
        return d[0]
    return None


def window_trades(cid, end_ts, up_tok):
    tr = get("https://data-api.polymarket.com/trades?market=" + cid + "&limit=300")
    if not isinstance(tr, list):
        return []
    out = []
    for x in tr:
        tts = x.get("timestamp")
        if tts is None:
            continue
        sec = end_ts - int(tts)
        if 0 <= sec <= WINDOW_LENGTH + 5 and str(x.get("asset")) == str(up_tok):
            out.append((int(tts), float(x.get("price"))))
    out.sort()
    return out


def best_ask(token):
    b = get("https://clob.polymarket.com/book?token_id=" + str(token))
    if not b or not b.get("asks"):
        return None
    return min(float(x["price"]) for x in b["asks"])


def get_winner(slug):
    m = market_info(slug)
    if not m:
        return None
    op = m.get("outcomePrices")
    if not op:
        return None
    try:
        p = json.loads(op)
        if max(float(x) for x in p) >= 0.9:
            outs = json.loads(m.get("outcomes") or "[]")
            i = max(range(len(p)), key=lambda k: float(p[k]))
            return "up" if str(outs[i]).lower().startswith("up") else "down"
    except Exception:
        pass
    return None


def signal(p_init, p_now):
    """
    Estrategia: momentum sobre el precio del outcome UP.
    Devuelve "up" / "down" / None segun donde apostaria el bot.

    Sustituye este cuerpo por otra logica para probar otras estrategias
    (mean reversion, arbitraje, ML, etc.).
    """
    change = p_now - p_init
    if abs(change) < MOMENTUM_THRESHOLD:
        return None
    return "up" if change > 0 else "down"


def main():
    ensure_csv()
    log("PAPER iniciado | BET=$%.2f | thresh=%.2fc | decision=%ds | asset=%s" % (
        BET_USDC, MOMENTUM_THRESHOLD * 100, DECISION_SECS, ASSET_PREFIX))
    decided = {}
    cache = {}
    processed = set()
    while True:
        try:
            now = int(time.time())
            t_live = (now // WINDOW_LENGTH) * WINDOW_LENGTH
            for T in (t_live, t_live + WINDOW_LENGTH):
                slug = "%s-%d" % (ASSET_PREFIX, T)
                end_ts = T + WINDOW_LENGTH
                secs_left = end_ts - now
                if slug in processed:
                    continue
                if not (DECISION_WINDOW[0] - 30 <= secs_left <= DECISION_WINDOW[1] + 30):
                    continue
                if slug not in cache:
                    m = market_info(slug)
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
                    cache[slug] = (m.get("conditionId"), str(toks[up_i]), str(toks[1 - up_i]), end_ts)
                cid, up_t, dn_t, _ = cache[slug]
                if not (DECISION_WINDOW[0] <= secs_left <= DECISION_WINDOW[1]):
                    continue
                wt = window_trades(cid, end_ts, up_t)
                if len(wt) < 2:
                    log("[%s] sin trades, SKIP" % slug)
                    processed.add(slug)
                    continue
                p_init = wt[0][1]
                p_now = wt[-1][1]
                side = signal(p_init, p_now)
                if side is None:
                    processed.add(slug)
                    continue
                tok = up_t if side == "up" else dn_t
                ask = best_ask(tok)
                if ask is None or ask >= 0.97:
                    log("[%s] ask invalido %s, SKIP" % (slug, ask))
                    processed.add(slug)
                    continue
                size = max(MIN_SHARES, round(BET_USDC / ask, 2))
                cost = size * ask * (1 + FEE_TAKER)
                log("[%s] *** PAPER %s @ %.3f | size=%.1f | cost=$%.2f ***" % (
                    slug, side.upper(), ask, size, cost))
                decided[slug] = {
                    "ts_iso": datetime.now(timezone.utc).isoformat(timespec="seconds"),
                    "slug": slug, "end_ts": end_ts,
                    "p_init": p_init, "p_decision": p_now, "change": p_now - p_init,
                    "signal_side": side, "ask_observed": ask,
                    "size_shares": size, "cost_paid": cost,
                    "status_at_decision": "PENDING",
                }
                processed.add(slug)
            to_close = [s for s, r in decided.items() if now - r["end_ts"] >= 360]
            for s in to_close:
                r = decided.pop(s)
                w = get_winner(s)
                if w is None:
                    r["winner"] = "?"
                    r["net_usdc"] = ""
                    log("[%s] outcome no disponible aun" % s)
                else:
                    r["winner"] = w
                    if w == r["signal_side"]:
                        r["net_usdc"] = round(r["size_shares"] * 1.0 - r["cost_paid"], 4)
                    else:
                        r["net_usdc"] = round(-r["cost_paid"], 4)
                    log("[%s] outcome=%s -> NET $%+.2f" % (s, w, r["net_usdc"]))
                with open(OUT, "a", newline="") as f:
                    csv.writer(f).writerow([
                        r["ts_iso"], r["slug"], r["end_ts"], r["p_init"], r["p_decision"], r["change"],
                        r["signal_side"], r["ask_observed"], r["size_shares"], r["cost_paid"],
                        r["status_at_decision"], r["winner"], r["net_usdc"],
                    ])
            if len(processed) > 300:
                processed = set(sorted(processed)[-150:])
            if len(cache) > 50:
                for k in sorted(cache.keys())[:-30]:
                    del cache[k]
        except Exception as e:
            log("error: %s" % e)
        time.sleep(LOOP_INTERVAL)


if __name__ == "__main__":
    main()
