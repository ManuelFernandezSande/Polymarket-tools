"""Tests del escaner sin conexion: se le pasan eventos y libros fijos.

    python -m unittest discover -s tests
"""
import json
import os
import sys
import tempfile
import unittest

os.environ["DATA_DIR"] = tempfile.mkdtemp()
sys.path.insert(0, os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
import arb_scanner as A  # noqa: E402


def market(fees=True, rate=0.05, closed=False, yes_price="0.3", active=True):
    m = {"outcomes": json.dumps(["Yes", "No"]), "outcomePrices": json.dumps([yes_price, "0.7"]),
         "clobTokenIds": json.dumps(["1", "2"]), "closed": closed, "active": active, "feesEnabled": fees}
    if fees and rate is not None:
        m["feeSchedule"] = {"rate": rate, "exponent": 1}
    return m


def event(markets):
    return {"slug": "e", "title": "e", "end_date": "2099-01-01T00:00:00Z", "markets": markets}


BOOKS_CHEAP = [[(0.30, 100.0)], [(0.30, 100.0)], [(0.30, 100.0)]]   # suma 0,90


class ScannerTest(unittest.TestCase):
    def test_se_sostiene_con_comisiones_conocidas(self):
        a = A.analyze(event([market(), market(), market()]), BOOKS_CHEAP)
        self.assertTrue(a["holds"], a["verdict"])
        self.assertGreater(a["net"], 0)

    def test_comision_desconocida_es_datos_insuficientes(self):
        # cobra comision pero no publica la tarifa: antes se tomaba como 0 y podia decir SE SOSTIENE
        a = A.analyze(event([market(), market(rate=None), market()]), BOOKS_CHEAP)
        self.assertFalse(a["holds"])
        self.assertTrue(a["verdict"].startswith("DATOS INSUFICIENTES"))

    def test_resultado_cerrado_sin_confirmar_descarta_el_evento(self):
        ev = {"negRisk": True, "markets": [market(), market(), market(), market(closed=True, yes_price=None)]}
        ev["markets"][3]["outcomePrices"] = "[]"
        self.assertIsNone(A.tradable_markets(ev))

    def test_resultado_cerrado_en_no_se_acepta(self):
        ev = {"negRisk": True, "markets": [market(), market(), market(), market(closed=True, yes_price="0")]}
        self.assertEqual(len(A.tradable_markets(ev)), 3)

    def test_margen_neto_por_lote(self):
        ev = event([market(fees=False), market(fees=False), market(fees=False)])
        self.assertAlmostEqual(A.net_per_set(ev, BOOKS_CHEAP), 0.10)
        self.assertIsNone(A.net_per_set(ev, [None] + BOOKS_CHEAP[1:]))

    def test_seguimiento_exige_liquidez(self):
        # margen neto de 0,07 $ por lote pero 1 sola accion por resultado: la deteccion lo
        # descarta por liquidez y el seguimiento tampoco debe contarlo como tiempo rentable
        ev = event([market(fees=False), market(fees=False), market(fees=False)])
        thin = [[(0.31, 1.0)], [(0.31, 1.0)], [(0.31, 1.0)]]
        self.assertFalse(A.analyze(ev, thin)["holds"])
        ok, n = A.still_actionable(ev, thin)
        self.assertFalse(ok)
        self.assertAlmostEqual(n, 0.07)
        self.assertTrue(A.still_actionable(ev, BOOKS_CHEAP)[0])

    def test_recorre_el_libro_mientras_compense(self):
        books = [[(0.30, 10.0), (0.40, 100.0)], [(0.30, 100.0)], [(0.30, 100.0)]]
        sets, cost, fee = A.walk_books(books, [(0.0, 1.0)] * 3)
        self.assertAlmostEqual(sets, 10.0)     # el siguiente lote costaria 1,00: no compensa
        self.assertAlmostEqual(cost, 9.0)


if __name__ == "__main__":
    unittest.main()
