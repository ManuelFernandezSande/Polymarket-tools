"""
Utilidades comunes de Data Tools: consultas a Polymarket, ganadores oficiales,
comisiones y precio real de una compra recorriendo el libro.

Todo lo que puede fallar distingue entre "la consulta fallo" (None) y "no hay nada"
(lista vacia), para no confundir un error de red con cero operaciones.
"""
import csv
import json
import os
import time

import requests

GAMMA = "https://gamma-api.polymarket.com"
CLOB = "https://clob.polymarket.com"
DATA_V2 = "https://data-api.polymarket.com/v2"


def ensure_csv_header(path, cols):
    """Crea el CSV con su cabecera o, si ya existe, exige que tenga exactamente esas
    columnas: no se mezclan filas nuevas con un CSV de una version anterior."""
    cols = list(cols)
    if os.path.exists(path) and os.path.getsize(path) > 0:
        with open(path, newline="") as f:
            first = next(csv.reader(f), [])
        if first != cols:
            raise SystemExit("%s tiene otras columnas (version anterior?). Renombralo o muevelo y vuelve a "
                             "arrancar." % path)
        return
    d = os.path.dirname(path)
    if d:
        os.makedirs(d, exist_ok=True)
    with open(path, "w", newline="") as f:
        csv.writer(f).writerow(cols)


def get_json(url, params=None, timeout=20, tries=3):
    """JSON de la URL, o None si la consulta fallo (red, HTTP != 200, JSON invalido)."""
    for i in range(tries):
        try:
            r = requests.get(url, params=params, timeout=timeout, headers={"User-Agent": "polymarket-data-tools"})
            if r.status_code == 200:
                return r.json()
        except (requests.RequestException, ValueError):
            pass
        time.sleep(1 + i)
    return None


# ------------------------------------------------------------------ mercados
def market_by_slug(slug):
    d = get_json(GAMMA + "/markets", {"slug": slug})
    return d[0] if isinstance(d, list) and d else None


def binary_tokens(market):
    """(outcomes, tokens) en el orden del mercado, o None si no es binario."""
    try:
        outs = [str(o) for o in json.loads(market.get("outcomes") or "[]")]
        toks = [str(t) for t in json.loads(market.get("clobTokenIds") or "[]")]
    except (ValueError, TypeError):
        return None
    if len(outs) != 2 or len(toks) != 2:
        return None
    return outs, toks


def book(token):
    return get_json(CLOB + "/book", {"token_id": token})


# ------------------------------------------------------------------ operaciones (Data API v2)
def trades(condition_id, max_pages=200):
    """
    Todas las operaciones de un mercado (Data API v2, paginada por cursor).
    Devuelve la lista (puede estar vacia) o None si alguna pagina fallo.
    La Data API v1 (/trades?market=) se retiro el 2-nov-2026.
    """
    out, cursor = [], None
    for _ in range(max_pages):
        params = {"condition": condition_id, "limit": 500}
        if cursor:
            params["cursor"] = cursor
        d = get_json(DATA_V2 + "/trades", params)
        if not isinstance(d, dict) or not isinstance(d.get("data"), list):
            return None
        out.extend(d["data"])
        cursor = (d.get("pagination") or {}).get("next_cursor")
        if not cursor:
            return out
    return None   # demasiadas paginas: mejor no dar un resultado incompleto


# ------------------------------------------------------------------ ganador oficial
def resolution(condition_id):
    """
    Indice del resultado ganador segun la resolucion OFICIAL (Data API v2
    /resolutions), o None si aun no esta resuelto o la consulta fallo.
    Nunca se deduce del precio: un mercado abierto a 0,91 no tiene ganador.
    """
    d = get_json(DATA_V2 + "/resolutions", {"condition": condition_id})
    rows = d.get("data") if isinstance(d, dict) else None
    if not rows:
        return None
    r = rows[0]
    if str(r.get("status", "")).lower() != "resolved":
        return None
    payouts = [float(x) for x in (r.get("payouts") or [])]
    winners = [i for i, x in enumerate(payouts) if x > 0]
    return winners[0] if len(winners) == 1 else None   # empates o pagos repartidos: no hay un ganador unico


# ------------------------------------------------------------------ comisiones y libro
def taker_fee_per_share(market, price):
    """
    Comision taker en USDC por accion a `price`, segun el feeSchedule del mercado
    (rate * (p*(1-p))**exponent). 0 si el mercado no cobra. None si cobra pero no
    publica la tarifa: comision DESCONOCIDA, que nunca debe tratarse como cero.
    """
    if not market.get("feesEnabled"):
        return 0.0
    fs = market.get("feeSchedule") or {}
    if fs.get("rate") is None:
        return None
    try:
        return float(fs["rate"]) * (price * (1.0 - price)) ** float(fs.get("exponent", 1))
    except (TypeError, ValueError):
        return None


def walk_asks(asks, shares):
    """
    Compra `shares` acciones recorriendo los asks de mejor a peor.
    Devuelve (acciones_compradas, coste_sin_comision, [(precio, acciones), ...]).
    Si no hay profundidad suficiente, compra lo que haya.
    """
    levels = sorted((float(a["price"]), float(a["size"])) for a in asks or [])
    left, cost, fills = shares, 0.0, []
    for p, s in levels:
        if left <= 1e-9:
            break
        take = min(left, s)
        fills.append((p, take))
        cost += p * take
        left -= take
    return shares - max(left, 0.0), cost, fills
