#!/usr/bin/env python3
"""
Envia UNA compra a Polymarket (CLOB V2) o consulta una orden ya enviada, y devuelve lo
que se ejecuto de verdad.

Llamado desde el bot en Java:
    python place_order.py <tokenId> BUY <precio_limite 0-1> <importe_usdc> [V3]
    python place_order.py STATUS <order_id>

Compra:
- Orden FAK (fill-and-kill): se compra lo que haya a <precio_limite> o menos, hasta
  <importe_usdc>, y el resto se cancela.
- Con V3 (compra detectada en el ExchangeV3), la orden se dirige por position_id, que en
  el SDK siempre selecciona el Exchange V3. Sin V3, por token_id.
- No sube la orden al minimo de acciones del mercado: si no llega, ERROR sin enviar nada.

Respuesta: UNA linea JSON
  {"status": "LLENADA" | "PARCIAL" | "SIN_CONTRAPARTIDA" | "PENDIENTE" | "CANCELADA" | "ERROR" | "DESCONOCIDO",
   "order_id": "...", "filled_shares": x, "paid_usdc": y, "error": "..."}
- PENDIENTE: Polymarket acepto la orden pero el resultado llega despues (estados
  delayed / live / unmatched). El bot reserva el importe y vuelve a preguntar con STATUS.
- DESCONOCIDO: fallo durante el envio sin rechazo explicito (p. ej. corte de red): la orden
  pudo llegar. El bot mantiene reservado el importe hasta que se revise a mano.
- En STATUS, paid_usdc es una cota superior (acciones llenadas x precio limite): el bot
  nunca cuenta menos gasto del real.

Usa py-clob-client-v2 (comprobado contra la interfaz de la version 1.2.2). ATENCION: el
envio de ordenes no se ha probado de extremo a extremo con dinero real en esta version;
empieza con DRY_RUN=true y luego importes minimos.
"""
import json
import os
import sys

from dotenv import load_dotenv

load_dotenv()
load_dotenv(os.path.join(os.path.dirname(os.path.abspath(__file__)), ".env"))

PENDING_STATES = {"delayed", "live", "unmatched"}


def out(status, order_id="", filled_shares=0.0, paid_usdc=0.0, error=""):
    print(json.dumps({"status": status, "order_id": order_id, "filled_shares": round(float(filled_shares), 6),
                      "paid_usdc": round(float(paid_usdc), 6), "error": error}))
    sys.exit(0 if status != "ERROR" else 1)


def client():
    for var in ("PRIVATE_KEY", "POLY_FUNDER_ADDRESS", "POLY_API_KEY", "POLY_API_SECRET", "POLY_API_PASSPHRASE"):
        if not os.environ.get(var):
            out("ERROR", error="falta %s en el .env" % var)
    from py_clob_client_v2 import ClobClient
    from py_clob_client_v2.clob_types import ApiCreds
    key = os.environ["PRIVATE_KEY"]
    return ClobClient(
        host="https://clob.polymarket.com", chain_id=137,
        key=key if key.startswith("0x") else "0x" + key,
        funder=os.environ["POLY_FUNDER_ADDRESS"],
        signature_type=int(os.environ.get("POLY_SIGNATURE_TYPE", "2")),
        creds=ApiCreds(api_key=os.environ["POLY_API_KEY"], api_secret=os.environ["POLY_API_SECRET"],
                       api_passphrase=os.environ["POLY_API_PASSPHRASE"]))


def market_order_args(token_id, amount, limit, v3):
    """Argumentos de la orden. V3 -> position_id (Exchange V3); si no, token_id."""
    from py_clob_client_v2 import OrderType
    from py_clob_client_v2.clob_types import MarketOrderArgs
    common = dict(amount=amount, side="BUY", price=limit, order_type=OrderType.FAK)
    return MarketOrderArgs(position_id=token_id, **common) if v3 else MarketOrderArgs(token_id=token_id, **common)


def buy(token_id, limit, amount, v3):
    if not (0 < limit < 1):
        out("ERROR", error="precio limite fuera de rango: %s" % limit)
    if amount <= 0:
        out("ERROR", error="importe no positivo")
    c = client()
    from py_clob_client_v2 import OrderType
    from py_clob_client_v2.clob_types import PartialCreateOrderOptions

    # minimo de acciones por orden del mercado (viene en el libro); 5 si no se puede leer
    try:
        book = c.get_order_book(token_id)
        raw = book.get("min_order_size") if isinstance(book, dict) else getattr(book, "min_order_size", None)
        min_size = float(raw) if raw else 5.0
    except Exception:
        min_size = 5.0
    if amount / limit < min_size - 1e-9:
        out("ERROR", error="el importe (%.2f $ a %.2f) no llega al minimo de %g acciones" % (amount, limit, min_size))

    try:   # preparacion: si falla, no se ha enviado nada
        opts = PartialCreateOrderOptions(neg_risk=c.get_neg_risk(token_id), tick_size=c.get_tick_size(token_id))
        args = market_order_args(token_id, amount, limit, v3)
    except Exception as e:
        out("ERROR", error="antes de enviar: %s" % str(e)[:280])
    try:   # envio
        resp = c.create_and_post_market_order(args, opts, order_type=OrderType.FAK)
    except Exception as e:
        msg, code = str(e), getattr(e, "status_code", None)
        if "no orders found to match" in msg.lower():
            out("SIN_CONTRAPARTIDA", error=msg[:300])
        if isinstance(code, int) and 400 <= code < 500:
            out("ERROR", error="rechazada por Polymarket: %s" % msg[:280])   # no se coloco
        # corte de red, error 5xx...: la orden pudo llegar. El bot reserva el importe.
        out("DESCONOCIDO", error=msg[:300])

    if not isinstance(resp, dict) or not resp:
        # la orden se envio y no sabemos que paso: el bot debe reservar, no liberar
        out("DESCONOCIDO", error="respuesta vacia o inesperada: %s" % str(resp)[:280])
    order_id = str(resp.get("orderID") or resp.get("orderId") or "")
    if not resp.get("success", True) or resp.get("errorMsg"):
        out("ERROR", order_id, error=str(resp.get("errorMsg") or resp)[:300])
    shares = float(resp.get("takingAmount") or 0)   # acciones recibidas
    paid = float(resp.get("makingAmount") or 0)     # USDC pagados
    state = str(resp.get("status") or "").lower()
    if state in PENDING_STATES or shares <= 0 or paid <= 0:
        # aceptada pero sin importes (delayed, live, unmatched, o matched sin cifras): hay que
        # consultarla. Sin id no se puede consultar: DESCONOCIDO, con el importe reservado.
        # "Sin contrapartida" solo sale del rechazo explicito "no orders found to match".
        if order_id:
            out("PENDIENTE", order_id, shares, paid)
        out("DESCONOCIDO", error="aceptada sin id de orden ni importes: %s" % str(resp)[:250])
    out("LLENADA" if paid >= amount - 0.01 else "PARCIAL", order_id, shares, paid)


def status(order_id):
    """Estado de una orden enviada. Final: llenada, parcial o cancelada. Si no, PENDIENTE."""
    c = client()
    try:
        o = c.get_order(order_id)
    except Exception as e:
        out("ERROR", order_id, error=str(e)[:300])
    if not isinstance(o, dict) or not o:
        out("ERROR", order_id, error="orden no encontrada")
    state = str(o.get("status") or "").lower()
    matched = float(o.get("size_matched") or 0)
    price = float(o.get("price") or 0)
    original = float(o.get("original_size") or 0)
    paid = matched * price   # cota superior: precio limite x acciones llenadas
    if state in PENDING_STATES:
        out("PENDIENTE", order_id, matched, paid)
    if state == "matched" and original and matched >= original - 1e-9:
        out("LLENADA", order_id, matched, paid)
    if state in ("matched", "canceled", "cancelled", "canceled_market_resolved"):
        out("PARCIAL" if matched > 0 else "CANCELADA", order_id, matched, paid)
    out("PENDIENTE", order_id, matched, paid, error="estado desconocido: %s" % state)


def main():
    a = sys.argv[1:]
    if len(a) == 2 and a[0].upper() == "STATUS":
        status(a[1])
    if len(a) in (4, 5) and a[1].upper() == "BUY" and (len(a) == 4 or a[4].upper() == "V3"):
        try:
            limit, amount = round(float(a[2]), 2), round(float(a[3]), 2)
        except ValueError:
            out("ERROR", error="precio o importe no numericos")
        buy(a[0], limit, amount, len(a) == 5)
    out("ERROR", error="uso: place_order.py <tokenId> BUY <precio_limite> <importe_usdc> [V3] | STATUS <order_id>")


if __name__ == "__main__":
    main()
