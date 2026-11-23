#!/usr/bin/env python3
"""
Envia UNA compra a Polymarket (CLOB V2) y devuelve lo que se ejecuto de verdad.

Llamado desde el bot en Java:
    python place_order.py <tokenId> BUY <precio_limite 0-1> <importe_usdc>

- Orden FAK (fill-and-kill): se compra lo que haya en el libro a <precio_limite> o menos,
  hasta <importe_usdc>, y el resto se cancela al momento. Nunca queda una orden abierta.
- Solo compras: el bot no copia ventas.
- No sube la orden al minimo de acciones del mercado: si <importe_usdc> no llega al
  minimo, responde ERROR sin enviar nada (el presupuesto lo controla el bot en Java).

Escribe UNA linea JSON en la salida, que el bot lee:
  {"status": "LLENADA" | "PARCIAL" | "SIN_CONTRAPARTIDA" | "ERROR",
   "order_id": "...", "filled_shares": x, "paid_usdc": y, "error": "..."}

Usa py-clob-client-v2 (comprobado contra la interfaz de la version 1.2.2). ATENCION: este envio de ordenes no se ha probado de extremo a
extremo con dinero real en esta version; empieza con DRY_RUN=true y luego importes minimos.
"""
import json
import os
import sys

from dotenv import load_dotenv

load_dotenv()
load_dotenv(os.path.join(os.path.dirname(os.path.abspath(__file__)), ".env"))


def out(status, order_id="", filled_shares=0.0, paid_usdc=0.0, error=""):
    print(json.dumps({"status": status, "order_id": order_id, "filled_shares": round(filled_shares, 6),
                      "paid_usdc": round(paid_usdc, 6), "error": error}))
    sys.exit(0 if status != "ERROR" else 1)


def main():
    if len(sys.argv) != 5 or sys.argv[2].upper() != "BUY":
        out("ERROR", error="uso: place_order.py <tokenId> BUY <precio_limite 0-1> <importe_usdc>")
    token_id = sys.argv[1]
    try:
        limit = round(float(sys.argv[3]), 2)
        amount = round(float(sys.argv[4]), 2)
    except ValueError:
        out("ERROR", error="precio o importe no numericos")
    if not (0 < limit < 1):
        out("ERROR", error="precio limite fuera de rango: %s" % limit)
    if amount <= 0:
        out("ERROR", error="importe no positivo")

    for var in ("PRIVATE_KEY", "POLY_FUNDER_ADDRESS", "POLY_API_KEY", "POLY_API_SECRET", "POLY_API_PASSPHRASE"):
        if not os.environ.get(var):
            out("ERROR", error="falta %s en el .env" % var)

    from py_clob_client_v2 import ClobClient, OrderType
    from py_clob_client_v2.clob_types import ApiCreds, MarketOrderArgs, PartialCreateOrderOptions

    key = os.environ["PRIVATE_KEY"]
    client = ClobClient(
        host="https://clob.polymarket.com", chain_id=137,
        key=key if key.startswith("0x") else "0x" + key,
        funder=os.environ["POLY_FUNDER_ADDRESS"],
        signature_type=int(os.environ.get("POLY_SIGNATURE_TYPE", "2")),
        creds=ApiCreds(api_key=os.environ["POLY_API_KEY"], api_secret=os.environ["POLY_API_SECRET"],
                       api_passphrase=os.environ["POLY_API_PASSPHRASE"]))

    # minimo de acciones por orden del mercado (viene en el libro); 5 si no se puede leer
    try:
        book = client.get_order_book(token_id)
        raw = book.get("min_order_size") if isinstance(book, dict) else getattr(book, "min_order_size", None)
        min_size = float(raw) if raw else 5.0
    except Exception:
        min_size = 5.0
    if amount / limit < min_size - 1e-9:
        out("ERROR", error="el importe (%.2f $ a %.2f) no llega al minimo de %g acciones" % (amount, limit, min_size))

    try:
        opts = PartialCreateOrderOptions(neg_risk=client.get_neg_risk(token_id), tick_size=client.get_tick_size(token_id))
        resp = client.create_and_post_market_order(
            MarketOrderArgs(token_id=token_id, amount=amount, side="BUY", price=limit, order_type=OrderType.FAK), opts,
            order_type=OrderType.FAK)
    except Exception as e:
        msg = str(e)
        if "no orders found to match" in msg.lower():
            out("SIN_CONTRAPARTIDA", error=msg[:300])   # el precio se fue por encima del limite
        out("ERROR", error=msg[:300])

    if not isinstance(resp, dict):
        out("ERROR", error="respuesta inesperada: %s" % str(resp)[:300])
    order_id = str(resp.get("orderID") or resp.get("orderId") or "")
    shares = float(resp.get("takingAmount") or 0)   # acciones recibidas
    paid = float(resp.get("makingAmount") or 0)     # USDC pagados
    if not resp.get("success", True) or resp.get("errorMsg"):
        out("ERROR", order_id, shares, paid, error=str(resp.get("errorMsg") or resp)[:300])
    if shares <= 0 or paid <= 0:
        out("SIN_CONTRAPARTIDA", order_id)
    out("LLENADA" if paid >= amount - 0.01 else "PARCIAL", order_id, shares, paid)


if __name__ == "__main__":
    main()
