#!/usr/bin/env python3
"""
Polymarket paper trader (bot en la sombra).

NO envia ordenes. Sigue la logica que seguiria un bot real: detecta una senal en cada
mercado vivo, simula la compra recorriendo el libro de ordenes en ese instante (lo que
de verdad se habria pagado, nivel a nivel, con la comision real del mercado), espera a
la resolucion OFICIAL y apunta el resultado.

- Precio realista: si a 0,50 solo hay 2 acciones y la apuesta necesita 10, las otras 8
  se pagan a los niveles siguientes (y si no hay bastante, la compra queda parcial).
- Comision: la del feeSchedule de cada mercado (rate * p * (1-p) por accion). Si el
  mercado cobra pero no publica la tarifa, la fila queda como "comision_desconocida" y
  sin beneficio calculado.
- Ganador: solo de la resolucion oficial (Data API v2 /resolutions). Mientras no la
  haya, la decision queda pendiente en data/<PAPER_OUT sin .csv>_pendientes.json (por
  defecto paper_trades_pendientes.json), tambien tras reiniciar.

La estrategia incluida es **momentum en mercados crypto de 5 min**: compara el precio
del resultado UP al principio del mercado con el de DECISION_SECS antes del cierre y
compra el lado que se ha movido si el cambio supera MOMENTUM_THRESHOLD. Para probar
otra estrategia, sustituye la funcion `signal()`.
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
OUT = os.path.join(DATA_DIR, os.environ.get("PAPER_OUT", "paper_trades.csv"))
LOG = os.path.join(DATA_DIR, os.environ.get("PAPER_LOG", "paper.log"))
# pendientes propios de cada simulador: se derivan del CSV de salida (PAPER_OUT), asi dos
# estrategias con distinto PAPER_OUT no se pisan aunque compartan DATA_DIR
PENDING = os.path.join(DATA_DIR, os.environ.get(
    "PAPER_PENDING", os.path.splitext(os.path.basename(OUT))[0] + "_pendientes.json"))

BET_USDC = float(os.environ.get("PAPER_BET_USDC", "5.00"))
DECISION_SECS = int(os.environ.get("PAPER_DECISION_SECS", "115"))
DECISION_WINDOW = (DECISION_SECS - 15, DECISION_SECS + 15)
MOMENTUM_THRESHOLD = float(os.environ.get("PAPER_MOMENTUM_THRESHOLD", "0.03"))
LOOP_INTERVAL = int(os.environ.get("PAPER_LOOP_INTERVAL", "3"))
WINDOW_LENGTH = int(os.environ.get("MARKET_WINDOW_SECONDS", "300"))
ASSET_PREFIX = os.environ.get("PAPER_ASSET_PREFIX", "eth-updown-5m")
MIN_SHARES_DEFAULT = float(os.environ.get("PAPER_MIN_SHARES", "5"))   # si el libro no publica su minimo
GIVE_UP_HOURS = 48

COLS = ["ts_iso", "slug", "end_ts", "p_init", "p_decision", "change", "signal_side",
        "best_ask", "shares_wanted", "shares_filled", "avg_price", "cost_usdc", "fee_usdc",
        "fee_status", "winner", "net_usdc"]


def log(m):
    line = "%s %s" % (datetime.now(timezone.utc).isoformat(timespec="seconds"), m)
    print(line, flush=True)
    try:
        with open(LOG, "a") as f:
            f.write(line + "\n")
    except OSError:
        pass


def ensure_csv():
    polyapi.ensure_csv_header(OUT, COLS)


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


def signal(p_init, p_now):
    """
    Estrategia: momentum sobre el precio del resultado UP.
    Devuelve "up" / "down" / None. Sustituye este cuerpo para probar otra logica.
    """
    change = p_now - p_init
    if abs(change) < MOMENTUM_THRESHOLD:
        return None
    return "up" if change > 0 else "down"


def simulate_buy(market, asks, bet_usdc, min_shares):
    """
    Simula una compra de `bet_usdc` recorriendo el libro. Devuelve un dict con lo
    comprado, el coste, la comision y su estado ("ok" o "desconocida").
    """
    levels = sorted((float(a["price"]), float(a["size"])) for a in asks)
    best = levels[0][0]
    wanted = max(min_shares, round(bet_usdc / best, 2))
    filled, cost, fills = polyapi.walk_asks(asks, wanted)
    fee, fee_status = 0.0, "ok"
    for p, q in fills:
        f = polyapi.taker_fee_per_share(market, p)
        if f is None:
            fee, fee_status = None, "desconocida"
            break
        fee += f * q
    return {"best_ask": best, "shares_wanted": wanted, "shares_filled": round(filled, 4),
            "avg_price": round(cost / filled, 4) if filled else None, "cost_usdc": round(cost, 4),
            "fee_usdc": None if fee is None else round(fee, 4), "fee_status": fee_status}


def net_result(d, winner):
    """Beneficio neto de una decision ya resuelta, o "" si no se puede calcular."""
    if d["fee_usdc"] is None or not d["shares_filled"]:
        return ""
    paid = d["cost_usdc"] + d["fee_usdc"]
    return round((d["shares_filled"] if winner == d["signal_side"] else 0.0) - paid, 4)


def write_row(d, winner, net):
    with open(OUT, "a", newline="") as f:
        csv.writer(f).writerow([d.get(c) if c not in ("winner", "net_usdc") else (winner if c == "winner" else net)
                                for c in COLS])


def resolve_pending(pending, now):
    changed = False
    for slug, d in list(pending.items()):
        if now < d["end_ts"]:
            continue
        idx = polyapi.resolution(d["cid"])
        if idx is not None:
            winner = "up" if d["outcomes"][idx].lower().startswith(("up", "yes")) else "down"
            net = net_result(d, winner)
            write_row(d, winner, net)
            log("[%s] resolucion oficial: %s -> neto %s" % (slug, winner, net if net != "" else "(no calculable)"))
            del pending[slug]
            changed = True
        elif (now - d["end_ts"]) / 3600 > GIVE_UP_HOURS:
            write_row(d, "sin_resolver", "")
            log("[%s] sin resolucion oficial tras %d h: se apunta como sin_resolver" % (slug, GIVE_UP_HOURS))
            del pending[slug]
            changed = True
    return changed


def main():
    ensure_csv()
    pending = load_pending()
    log("PAPER iniciado | apuesta=%.2f $ | umbral=%.0fc | decision a %ds | %s | pendientes recuperados: %d" % (
        BET_USDC, MOMENTUM_THRESHOLD * 100, DECISION_SECS, ASSET_PREFIX, len(pending)))
    cache, processed, last_resolve = {}, set(), 0
    while True:
        try:
            now = int(time.time())
            t_live = (now // WINDOW_LENGTH) * WINDOW_LENGTH
            for T in (t_live, t_live + WINDOW_LENGTH):
                slug, end_ts = "%s-%d" % (ASSET_PREFIX, T), T + WINDOW_LENGTH
                secs_left = end_ts - now
                if slug in processed or slug in pending:
                    continue
                if not (DECISION_WINDOW[0] - 30 <= secs_left <= DECISION_WINDOW[1] + 30):
                    continue
                if slug not in cache:
                    m = polyapi.market_by_slug(slug)
                    bt = polyapi.binary_tokens(m) if m else None
                    if not bt or not m.get("conditionId"):
                        continue
                    outs, toks = bt
                    up_i = 0 if outs[0].lower().startswith(("up", "yes")) else 1
                    cache[slug] = {"market": m, "outcomes": outs, "up": toks[up_i], "down": toks[1 - up_i]}
                c = cache[slug]
                if not (DECISION_WINDOW[0] <= secs_left <= DECISION_WINDOW[1]):
                    continue
                processed.add(slug)
                tr = polyapi.trades(c["market"]["conditionId"])
                if tr is None:
                    log("[%s] la consulta de operaciones FALLO: sin decision" % slug)
                    continue
                ups = sorted((int(x["timestamp"]), float(x["price"])) for x in tr
                             if str(x.get("token_id")) == c["up"] and x.get("timestamp")
                             and 0 <= end_ts - int(x["timestamp"]) <= WINDOW_LENGTH + 5)
                if len(ups) < 2:
                    log("[%s] %d operaciones de UP en la ventana: sin senal" % (slug, len(ups)))
                    continue
                side = signal(ups[0][1], ups[-1][1])
                if side is None:
                    continue
                b = polyapi.book(c[side])
                if not b or not b.get("asks"):
                    log("[%s] sin libro de venta para %s: sin decision" % (slug, side))
                    continue
                min_sh = float(b.get("min_order_size") or MIN_SHARES_DEFAULT)
                sim = simulate_buy(c["market"], b["asks"], BET_USDC, min_sh)
                d = dict(sim, ts_iso=datetime.now(timezone.utc).isoformat(timespec="seconds"), slug=slug,
                         end_ts=end_ts, p_init=ups[0][1], p_decision=ups[-1][1],
                         change=round(ups[-1][1] - ups[0][1], 4), signal_side=side,
                         cid=c["market"]["conditionId"], outcomes=c["outcomes"])
                pending[slug] = d
                save_pending(pending)
                log("[%s] PAPER %s: %.2f de %.2f acciones a %.3f de media | coste %.2f $ + comision %s" % (
                    slug, side.upper(), sim["shares_filled"], sim["shares_wanted"], sim["avg_price"] or 0,
                    sim["cost_usdc"], ("%.3f $" % sim["fee_usdc"]) if sim["fee_usdc"] is not None else "DESCONOCIDA"))
            if now - last_resolve >= 30:
                last_resolve = now
                if resolve_pending(pending, now):
                    save_pending(pending)
            if len(processed) > 300:
                processed = set(sorted(processed)[-150:])
            for k in [k for k in cache if k not in pending and int(k.rsplit("-", 1)[1]) < t_live - WINDOW_LENGTH]:
                del cache[k]
        except Exception as e:
            log("error: %s" % e)
        time.sleep(LOOP_INTERVAL)


if __name__ == "__main__":
    main()
