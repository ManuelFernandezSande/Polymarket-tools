"""Tests de place_order.py sin conexion ni claves reales: se sustituye py_clob_client_v2
por un cliente falso y se comprueba que la respuesta del script refleja lo EJECUTADO.

    python -m unittest discover -s tests
"""
import io
import json
import os
import runpy
import sys
import types
import unittest
from contextlib import redirect_stdout

SCRIPT = os.path.join(os.path.dirname(os.path.dirname(os.path.abspath(__file__))), "place_order.py")


def fake_sdk(response=None, raise_msg=None, calls=None, min_size="5", order=None, status_code=None):
    """Modulos falsos de py_clob_client_v2 y dotenv."""
    mod = types.ModuleType("py_clob_client_v2")
    types_mod = types.ModuleType("py_clob_client_v2.clob_types")

    class FakeClient:
        def __init__(self, **kw):
            pass

        def get_neg_risk(self, token):
            return False

        def get_tick_size(self, token):
            return "0.01"

        def get_order_book(self, token):
            return {"min_order_size": min_size}

        def create_and_post_market_order(self, args, opts, order_type=None):
            if calls is not None:
                calls.append((args, order_type))
            if raise_msg:
                e = Exception(raise_msg)
                e.status_code = status_code
                raise e
            return response

        def get_order(self, order_id):
            return order

    class Obj:
        def __init__(self, *a, **kw):
            self.__dict__.update(kw)

    mod.ClobClient = FakeClient
    mod.OrderType = types.SimpleNamespace(FAK="FAK", GTC="GTC")
    types_mod.ApiCreds = Obj
    types_mod.MarketOrderArgs = Obj
    types_mod.PartialCreateOrderOptions = Obj
    dotenv = types.ModuleType("dotenv")
    dotenv.load_dotenv = lambda *a, **k: None
    return {"py_clob_client_v2": mod, "py_clob_client_v2.clob_types": types_mod, "dotenv": dotenv}


def run(args, **sdk):
    env = {"PRIVATE_KEY": "0x" + "1" * 64, "POLY_FUNDER_ADDRESS": "0xf", "POLY_API_KEY": "k",
           "POLY_API_SECRET": "s", "POLY_API_PASSPHRASE": "p"}
    saved_mods = {k: sys.modules.get(k) for k in ("py_clob_client_v2", "py_clob_client_v2.clob_types", "dotenv")}
    saved_env, saved_argv = dict(os.environ), sys.argv
    sys.modules.update(fake_sdk(**sdk))
    os.environ.update(env)
    sys.argv = ["place_order.py"] + args
    buf = io.StringIO()
    try:
        with redirect_stdout(buf):
            try:
                runpy.run_path(SCRIPT, run_name="__main__")
            except SystemExit:
                pass
    finally:
        for k, v in saved_mods.items():
            if v is None:
                sys.modules.pop(k, None)
            else:
                sys.modules[k] = v
        os.environ.clear()
        os.environ.update(saved_env)
        sys.argv = saved_argv
    return json.loads(buf.getvalue().strip().splitlines()[-1])


class PlaceOrderTest(unittest.TestCase):
    def test_orden_llenada(self):
        calls = []
        r = run(["tok", "BUY", "0.60", "3.00"], calls=calls,
                response={"success": True, "orderID": "o1", "takingAmount": "5", "makingAmount": "3.00"})
        self.assertEqual(r["status"], "LLENADA")
        self.assertAlmostEqual(r["paid_usdc"], 3.0)
        self.assertEqual(calls[0][1], "FAK")   # nunca deja ordenes abiertas

    def test_llenada_en_parte(self):
        r = run(["tok", "BUY", "0.60", "3.00"],
                response={"success": True, "orderID": "o2", "takingAmount": "2", "makingAmount": "1.20"})
        self.assertEqual(r["status"], "PARCIAL")
        self.assertAlmostEqual(r["paid_usdc"], 1.2)

    def test_sin_contrapartida(self):
        r = run(["tok", "BUY", "0.60", "3.00"], raise_msg="no orders found to match with FAK order")
        self.assertEqual(r["status"], "SIN_CONTRAPARTIDA")
        self.assertEqual(r["paid_usdc"], 0)

    def test_respuesta_sin_exito_es_error(self):
        r = run(["tok", "BUY", "0.60", "3.00"], response={"success": False, "errorMsg": "not enough balance"})
        self.assertEqual(r["status"], "ERROR")
        self.assertEqual(r["paid_usdc"], 0)

    def test_por_debajo_del_minimo_no_envia(self):
        calls = []
        r = run(["tok", "BUY", "0.60", "1.00"], calls=calls, response={"success": True})
        self.assertEqual(r["status"], "ERROR")
        self.assertIn("minimo", r["error"])
        self.assertEqual(calls, [])            # no se envio nada

    def test_respeta_el_minimo_del_mercado(self):
        calls = []
        # 3 $ a 0,60 son 5 acciones: valen si el minimo es 5, no si es 10
        r = run(["tok", "BUY", "0.60", "3.00"], calls=calls, min_size="10", response={"success": True})
        self.assertEqual(r["status"], "ERROR")
        self.assertIn("10", r["error"])
        self.assertEqual(calls, [])

    def test_orden_retrasada_queda_pendiente(self):
        # aceptada (success, id) pero status=delayed y sin importes: NO es "sin contrapartida"
        r = run(["tok", "BUY", "0.60", "3.00"], response={"success": True, "orderID": "o3", "status": "delayed"})
        self.assertEqual(r["status"], "PENDIENTE")
        self.assertEqual(r["order_id"], "o3")

    def test_respuesta_vacia_es_desconocido(self):
        self.assertEqual(run(["tok", "BUY", "0.60", "3.00"], response={})["status"], "DESCONOCIDO")
        self.assertEqual(run(["tok", "BUY", "0.60", "3.00"], response=None)["status"], "DESCONOCIDO")

    def test_aceptada_sin_id_es_desconocido(self):
        r = run(["tok", "BUY", "0.60", "3.00"], response={"success": True, "status": "delayed"})
        self.assertEqual(r["status"], "DESCONOCIDO")

    def test_aceptada_con_id_y_sin_importes_se_consulta(self):
        r = run(["tok", "BUY", "0.60", "3.00"], response={"success": True, "orderID": "o9"})
        self.assertEqual(r["status"], "PENDIENTE")

    def test_corte_de_red_al_enviar_es_desconocido(self):
        r = run(["tok", "BUY", "0.60", "3.00"], raise_msg="Request exception: timed out")
        self.assertEqual(r["status"], "DESCONOCIDO")   # pudo llegar: el bot reserva

    def test_rechazo_4xx_es_error(self):
        r = run(["tok", "BUY", "0.60", "3.00"], raise_msg="not enough balance", status_code=400)
        self.assertEqual(r["status"], "ERROR")

    def test_compra_del_v3_va_por_position_id(self):
        calls = []
        run(["pos", "BUY", "0.60", "3.00", "V3"], calls=calls,
            response={"success": True, "orderID": "o4", "takingAmount": "5", "makingAmount": "3.00"})
        self.assertEqual(getattr(calls[0][0], "position_id", None), "pos")
        self.assertIsNone(getattr(calls[0][0], "token_id", None))
        calls = []
        run(["tok", "BUY", "0.60", "3.00"], calls=calls,
            response={"success": True, "orderID": "o5", "takingAmount": "5", "makingAmount": "3.00"})
        self.assertEqual(getattr(calls[0][0], "token_id", None), "tok")

    def test_status_pendiente_parcial_y_cancelada(self):
        r = run(["STATUS", "o3"], order={"status": "DELAYED", "size_matched": "0", "price": "0.6", "original_size": "5"})
        self.assertEqual(r["status"], "PENDIENTE")
        r = run(["STATUS", "o3"], order={"status": "CANCELED", "size_matched": "2", "price": "0.6", "original_size": "5"})
        self.assertEqual(r["status"], "PARCIAL")
        self.assertAlmostEqual(r["paid_usdc"], 1.2)
        r = run(["STATUS", "o3"], order={"status": "CANCELED", "size_matched": "0", "price": "0.6", "original_size": "5"})
        self.assertEqual(r["status"], "CANCELADA")
        r = run(["STATUS", "o3"], order={"status": "MATCHED", "size_matched": "5", "price": "0.6", "original_size": "5"})
        self.assertEqual(r["status"], "LLENADA")

    def test_no_vende(self):
        r = run(["tok", "SELL", "0.60", "3.00"], response={"success": True})
        self.assertEqual(r["status"], "ERROR")


if __name__ == "__main__":
    unittest.main()
