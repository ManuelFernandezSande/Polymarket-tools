"""Tests de Data Tools sin conexion: se sustituye polyapi.get_json por respuestas fijas.

    python -m unittest discover -s tests
"""
import os
import sys
import tempfile
import unittest
from unittest import mock

HERE = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
sys.path.insert(0, HERE)

import polyapi  # noqa: E402


class ResolutionTest(unittest.TestCase):
    def test_resuelto_con_un_ganador(self):
        with mock.patch.object(polyapi, "get_json", return_value={"data": [{"status": "resolved", "payouts": [0, 1000000]}]}):
            self.assertEqual(polyapi.resolution("c"), 1)

    def test_no_resuelto_aunque_el_precio_este_a_091(self):
        # el ganador nunca sale del precio: sin resolucion oficial, no hay ganador
        with mock.patch.object(polyapi, "get_json", return_value={"data": [{"status": "proposed", "payouts": []}]}):
            self.assertIsNone(polyapi.resolution("c"))

    def test_pago_repartido_no_es_ganador_unico(self):
        with mock.patch.object(polyapi, "get_json", return_value={"data": [{"status": "resolved", "payouts": [500000, 500000]}]}):
            self.assertIsNone(polyapi.resolution("c"))

    def test_consulta_fallida(self):
        with mock.patch.object(polyapi, "get_json", return_value=None):
            self.assertIsNone(polyapi.resolution("c"))


class TradesTest(unittest.TestCase):
    def test_pagina_hasta_el_final(self):
        pages = [{"data": [{"price": 0.5}], "pagination": {"next_cursor": "x"}},
                 {"data": [{"price": 0.6}], "pagination": {"next_cursor": None}}]
        with mock.patch.object(polyapi, "get_json", side_effect=pages):
            self.assertEqual(len(polyapi.trades("c")), 2)

    def test_cero_operaciones_no_es_fallo(self):
        with mock.patch.object(polyapi, "get_json", return_value={"data": [], "pagination": {"next_cursor": None}}):
            self.assertEqual(polyapi.trades("c"), [])

    def test_una_pagina_fallida_invalida_todo(self):
        pages = [{"data": [{"price": 0.5}], "pagination": {"next_cursor": "x"}}, None]
        with mock.patch.object(polyapi, "get_json", side_effect=pages):
            self.assertIsNone(polyapi.trades("c"))


class FeesAndBookTest(unittest.TestCase):
    def test_comision(self):
        self.assertEqual(polyapi.taker_fee_per_share({"feesEnabled": False}, 0.5), 0.0)
        self.assertIsNone(polyapi.taker_fee_per_share({"feesEnabled": True}, 0.5))   # cobra pero sin tarifa
        f = polyapi.taker_fee_per_share({"feesEnabled": True, "feeSchedule": {"rate": 0.07, "exponent": 1}}, 0.6)
        self.assertAlmostEqual(f, 0.07 * 0.6 * 0.4)

    def test_recorre_el_libro(self):
        asks = [{"price": "0.52", "size": "100"}, {"price": "0.50", "size": "2"}]
        filled, cost, fills = polyapi.walk_asks(asks, 10)
        self.assertAlmostEqual(filled, 10)
        self.assertAlmostEqual(cost, 2 * 0.50 + 8 * 0.52)

    def test_profundidad_insuficiente(self):
        filled, cost, _ = polyapi.walk_asks([{"price": "0.5", "size": "3"}], 10)
        self.assertAlmostEqual(filled, 3)


class PaperTraderTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.mkdtemp()
        os.environ["DATA_DIR"] = self.tmp
        sys.modules.pop("paper_trader", None)
        import paper_trader
        self.pt = paper_trader

    def test_simulacion_con_comision_real_y_libro(self):
        m = {"feesEnabled": True, "feeSchedule": {"rate": 0.07, "exponent": 1}}
        sim = self.pt.simulate_buy(m, [{"price": "0.50", "size": "2"}, {"price": "0.55", "size": "100"}], 5.0, 5)
        self.assertEqual(sim["shares_wanted"], 10.0)
        self.assertAlmostEqual(sim["cost_usdc"], 2 * 0.50 + 8 * 0.55, places=4)
        self.assertAlmostEqual(sim["fee_usdc"], 0.07 * (2 * 0.5 * 0.5 + 8 * 0.55 * 0.45), places=4)

    def test_comision_desconocida_no_da_beneficio(self):
        sim = self.pt.simulate_buy({"feesEnabled": True}, [{"price": "0.5", "size": "50"}], 5.0, 5)
        self.assertEqual(sim["fee_status"], "desconocida")
        d = dict(sim, signal_side="up")
        self.assertEqual(self.pt.net_result(d, "up"), "")

    def test_pendiente_sobrevive_y_no_se_resuelve_sin_resolucion_oficial(self):
        d = {"slug": "s", "end_ts": 100, "cid": "c", "outcomes": ["Up", "Down"], "signal_side": "up",
             "shares_filled": 10, "cost_usdc": 5.0, "fee_usdc": 0.1}
        self.pt.save_pending({"s": d})
        pending = self.pt.load_pending()   # "reinicio"
        with mock.patch.object(polyapi, "resolution", return_value=None):
            self.assertFalse(self.pt.resolve_pending(pending, now=200))
        self.assertIn("s", pending)
        with mock.patch.object(polyapi, "resolution", return_value=0):
            self.assertTrue(self.pt.resolve_pending(pending, now=300))
        self.assertNotIn("s", pending)

    def test_cada_estrategia_tiene_sus_pendientes(self):
        a = self.pt.PENDING
        os.environ["PAPER_OUT"] = "agresiva.csv"
        try:
            sys.modules.pop("paper_trader", None)
            import paper_trader as other
            self.assertNotEqual(a, other.PENDING)
            self.assertTrue(other.PENDING.endswith("agresiva_pendientes.json"))
        finally:
            del os.environ["PAPER_OUT"]

    def test_csv_de_version_anterior_no_se_mezcla(self):
        with open(self.pt.OUT, "w", newline="") as f:
            f.write("timestamp,slug,side\n")
        with self.assertRaises(SystemExit):
            self.pt.ensure_csv()
        os.remove(self.pt.OUT)
        self.pt.ensure_csv()          # nuevo: se crea con la cabecera actual
        self.pt.ensure_csv()          # y se acepta al volver a arrancar


if __name__ == "__main__":
    unittest.main()
