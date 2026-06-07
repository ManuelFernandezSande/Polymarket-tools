#!/usr/bin/env python3
"""
Coloca una orden en Polymarket CLOB usando py-clob-client-v2 (CLOB V2).

Llamado desde Java:
    python place_order.py <tokenId> <BUY|SELL> <priceCents> <amountUsdc>

Polymarket migro a CLOB V2 el 2026-04-28. El SDK antiguo py-clob-client firma
con dominio EIP-712 viejo y la API V2 lo rechaza (order_version_mismatch),
por lo que aqui se usa py-clob-client-v2.

Polymarket bloquea las IPs de centros de datos (servidores en la nube). Si lo
ejecutas en un servidor alquilado, configura un proxy residencial en el .env
(PROXY_URL). Desde un PC normal en casa no hace falta.
"""
import os
import sys
import json

from dotenv import load_dotenv

# Carga .env del cwd o del directorio del script
load_dotenv()
load_dotenv(os.path.join(os.path.dirname(os.path.abspath(__file__)), ".env"))

PROXY_URL = os.environ.get("PROXY_URL", "").strip()
if PROXY_URL:
    os.environ["HTTP_PROXY"] = PROXY_URL
    os.environ["HTTPS_PROXY"] = PROXY_URL

sys.stdout.reconfigure(encoding="utf-8")

# py-clob-client-v2 trae su propio httpx.Client que NO respeta HTTP_PROXY/HTTPS_PROXY.
# Lo reemplazamos para que salga por el proxy configurado.
if PROXY_URL:
    import httpx
    import py_clob_client_v2.http_helpers.helpers as _hh
    _hh._http_client = httpx.Client(http2=True, proxy=PROXY_URL, timeout=30)

from py_clob_client_v2 import ClobClient, OrderArgs, OrderType
from py_clob_client_v2.clob_types import ApiCreds, PartialCreateOrderOptions

PRIVATE_KEY    = os.environ["PRIVATE_KEY"]
FUNDER         = os.environ["POLY_FUNDER_ADDRESS"]
API_KEY        = os.environ["POLY_API_KEY"]
API_SECRET     = os.environ["POLY_API_SECRET"]
API_PASSPHRASE = os.environ["POLY_API_PASSPHRASE"]
SIGNATURE_TYPE = int(os.environ.get("POLY_SIGNATURE_TYPE", "2"))

if not PRIVATE_KEY.startswith("0x"):
    PRIVATE_KEY = "0x" + PRIVATE_KEY


def main():
    if len(sys.argv) != 5:
        print(json.dumps({"error": "Uso: place_order.py <tokenId> <side> <priceCents> <amountUsdc>"}))
        sys.exit(1)

    token_id = sys.argv[1]
    side_str = sys.argv[2].upper()
    price_cents = float(sys.argv[3])
    amount_usdc = float(sys.argv[4])

    price = round(price_cents / 100.0, 2)
    if price <= 0 or price >= 1:
        print(json.dumps({"error": f"Precio fuera de rango: {price}"}))
        sys.exit(1)

    side = "BUY" if side_str == "BUY" else "SELL"

    # Minimo 5 shares por mercado (regla del CLOB de Polymarket)
    size = round(amount_usdc / price, 2)
    if size < 5.0:
        size = 5.0

    client = ClobClient(
        host="https://clob.polymarket.com",
        chain_id=137,
        key=PRIVATE_KEY,
        funder=FUNDER,
        signature_type=SIGNATURE_TYPE,
        creds=ApiCreds(api_key=API_KEY, api_secret=API_SECRET, api_passphrase=API_PASSPHRASE),
    )

    try:
        neg_risk = client.get_neg_risk(token_id)
        tick_size = client.get_tick_size(token_id)
        order_args = OrderArgs(token_id=token_id, price=price, size=size, side=side)
        resp = client.create_and_post_order(
            order_args,
            PartialCreateOrderOptions(neg_risk=neg_risk, tick_size=tick_size),
            order_type=OrderType.GTC,
        )
        ok = bool(resp.get("success")) if isinstance(resp, dict) else False
        if ok:
            print(json.dumps({"success": True, "response": resp, "size": size, "price": price}))
        else:
            print(json.dumps({"error": "post sin success", "response": resp}))
            sys.exit(1)
    except Exception as e:
        print(json.dumps({"error": str(e)}))
        sys.exit(1)


if __name__ == "__main__":
    main()
