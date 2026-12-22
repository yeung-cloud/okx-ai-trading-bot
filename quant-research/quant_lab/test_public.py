import gzip
import hashlib
import json
from pathlib import Path
import tempfile
import unittest
import zipfile

from quant_lab.public import capture, ingest, read_archive, read_manifest


BTC = "BTC-USDT-SWAP"
START = 1735689600000


class PublicDataTests(unittest.TestCase):
    def setUp(self):
        work = tempfile.TemporaryDirectory()
        self.addCleanup(work.cleanup)
        self.base = Path(work.name)
        self.out = self.base / "out"

    def zipped(self, name, data):
        src = self.base / (name + ".zip")
        with zipfile.ZipFile(src, "x", zipfile.ZIP_DEFLATED) as archive:
            archive.writestr(name + ".csv", data)
        return src

    def exported(self, *records):
        src = self.base / "public.jsonl"
        with src.open("x") as output:
            for item in records:
                print(json.dumps(item), file=output)
        return src

    def test_binance_um_header_klines_checksum_and_utc_partition(self):
        header = ("open_time,open,high,low,close,volume,close_time,quote_volume,count,"
                  "taker_buy_volume,taker_buy_quote_volume,ignore\n")
        lines = [f"{t},100,110,90,105,2,{t+59999},200,17,1,100,0\n"
                 for t in (START, START + 86400000)]
        source = self.zipped("BTCUSDT-1m-2025-01", header + "".join(lines))
        expected = hashlib.sha256(source.read_bytes()).hexdigest()
        stats = ingest(source, self.out, "binance-um", BTC, "candles",
                       received_ms=START + 90000000, expected_sha256=expected)
        self.assertEqual(read_manifest(self.out), stats)
        self.assertEqual(stats["inputSha256"], expected)
        self.assertEqual(stats["missingMinutes"], 1439)
        self.assertEqual(len(stats["files"]), 2)
        part = self.out / "binance-um" / BTC / "2025-01-01" / "candles.jsonl.gz"
        with gzip.open(part, "rt") as raw:
            self.assertEqual(json.loads(raw.readline())["raw"], lines[0].strip().split(","))
        row, other = read_archive(self.out)
        self.assertEqual((row.kind, row.event_ms, row.received_ms, row.values),
                         ("candles", START, START + 90000000, (100., 110., 90., 105., 2.)))
        self.assertFalse(row.visible(START + 60000))
        self.assertTrue(row.visible(START + 90000000))
        self.assertEqual(other.event_ms, START + 86400000)
        with self.assertRaises(FileExistsError):
            ingest(source, self.out, "binance-um", BTC, "candles", received_ms=START + 90000000)
        part.write_bytes(part.read_bytes()[:-1])
        with self.assertRaisesRegex(ValueError, "fingerprint"):
            list(read_archive(self.out))

    def test_tick_side_and_duplicates_and_gaps_and_explicit_modeled_availability(self):
        row = f"5,100,2,200,{START},true\n"
        src = self.zipped("BTCUSDT-trades-2025-01-01", row + row + f"7,101,1,101,{START+1},false\n")
        audit = ingest(src, self.out, "binance-um", BTC, "trades", modeled_delay_ms=35)
        self.assertEqual((audit["records"], audit["duplicates"], audit["missingTradeIds"]), (2, 1, 1))
        sell, buy = read_archive(self.out)
        self.assertEqual((sell.values, buy.values), ((100., -200.), (101., 101.)))
        self.assertEqual(audit["timing"], "MODELED")
        self.assertFalse(sell.visible(START + 35))
        self.assertTrue(sell.visible(START + 36))

    def test_invalid_checksum_symbol_missing_or_conflicting_arrival_rejected(self):
        src = self.zipped("BTCUSDT-trades-2025-01-01",
                          f"1,101,1,101,{START},false\n1,102,1,102,{START},true\n")
        for name, options in [(BTC, {}), (BTC, dict(expected_sha256="0"*64, received_ms=START)),
                              (BTC, dict(received_ms=START, modeled_delay_ms=0)),
                              ("../BTC", dict(received_ms=START)), ("ETH-USDT-SWAP", dict(received_ms=START)),
                              (BTC, dict(received_ms=START))]:
            with self.subTest(name=name, options=options), self.assertRaises(ValueError):
                ingest(src, self.out, "binance-um", name, "trades", **options)
        self.assertFalse(self.out.exists())

    def test_mislabeled_partition_and_invalid_ccxt_identity_fail_closed(self):
        src = self.zipped("BTCUSDT-trades-2025-02-01", f"1,101,1,101,{START},false\n")
        with self.assertRaisesRegex(ValueError, "date"):
            ingest(src, self.out, "binance-um", BTC, "trades", received_ms=START)
        bad = self.exported({"receivedAtMs": START, "data": {
            "timestamp": START, "symbol": "BTC/USDT:USDT", "id": 1.5, "price": 100, "cost": 50, "side": "buy"}})
        with self.assertRaisesRegex(ValueError, "trade"):
            ingest(bad, self.out, "ccxt-okx", BTC, "trades")

    def test_untrusted_member_and_unfinished_candle_rejected(self):
        source = self.zipped("BTCUSDT-1m-2025-01-01", f"{START},10,11,9,10,4,{START+59999},40,10,1,10,0\n")
        with self.assertRaises(ValueError):
            ingest(source, self.out, "binance-um", BTC, "candles", received_ms=START + 20000)
        with zipfile.ZipFile(source, "a") as z:
            z.writestr("../other.csv", "extra")
        with self.assertRaises(ValueError):
            ingest(source, self.out, "binance-um", BTC, "candles", received_ms=START + 60000)

    def test_ccxt_book_only_normalized_levels_and_strict_arrival(self):
        src = self.exported({"receivedAtMs": START + 300, "data": {
            "timestamp": START, "symbol": "BTC/USDT:USDT",
            "bids": [[99, 2], [98, 1]], "asks": [[101, 1], [102, 5]]}})
        ingest(src, self.out, "ccxt-okx", BTC, "depth")
        book, = read_archive(self.out)
        self.assertFalse(book.visible(START + 300))
        self.assertTrue(book.visible(START + 301))
        self.assertEqual(book.values, (99., 101., 296., 611.))

    def test_invalid_export_or_crossed_book_rejected(self):
        for item in ({"receivedAtMs": START, "data": {"timestamp": START, "bids": [[99, 1]],
                                                      "asks": [[98, 5]], "symbol": "BTC/USDT:USDT"}},
                     {"receivedAtMs": START, "data": {"timestamp": START, "bids": [[97, 1]],
                                                      "asks": [[98, 5]], "symbol": "ETH/USDT:USDT"}},
                     {"receivedAtMs": START, "extra": "unsupported", "data": []}):
            src = self.base / "public.jsonl"
            src.write_text(json.dumps(item) + "\n")
            with self.assertRaises(ValueError):
                ingest(src, self.out, "ccxt-okx", BTC, "depth")

    def test_ccxt_amount_open_interest_and_rate_use_source_timestamp(self):
        for kind, field, value in (("oi", "openInterestAmount", 150), ("funding", "fundingRate", -.001)):
            directory = self.base / kind
            source = self.base / (kind + ".jsonl")
            source.write_text(json.dumps({"receivedAtMs": START + 1, "data": {
                "timestamp": START, "symbol": "BTC/USDT:USDT", field: value}}))
            ingest(source, directory, "ccxt-okx", BTC, kind)
            record, = read_archive(directory)
            self.assertEqual((record.event_ms, record.values), (START, (value,)))

    def test_openbb_observation_date_does_not_equal_release(self):
        src = self.exported({"receivedAtMs": START + 10, "publishedAtMs": START,
                             "data": {"date": "2024-12-01", "value": 0.3}})
        ingest(src, self.out, "openbb", "CPI", "macro")
        item, = read_archive(self.out)
        self.assertEqual((item.event_ms, item.values), (START, (.3,)))
        self.assertFalse(item.visible(START + 1))
        self.assertTrue(item.visible(START + 11))
        with self.assertRaises(ValueError):
            ingest(src, self.base / "fake", "openbb", "CPI", "macro", modeled_delay_ms=0)

    def test_ccxt_public_adapter_with_fake_client_rejects_credentials_and_unsupported_methods(self):
        class Fake:
            id = "okx"
            apiKey = None
            calls = []

            def fetch_open_interest(self, symbol):
                self.calls.append(symbol)
                return {"symbol": symbol, "timestamp": START, "openInterestAmount": 4, "info": {}}

        client = Fake()
        item, = capture(client, BTC, "oi", now_ms=lambda: START + 3)
        self.assertEqual(item["receivedAtMs"], START + 3)
        self.assertNotIn("info", item["data"])
        with self.assertRaises(ValueError):
            capture(client, BTC, "positions")
        client.apiKey = "fixture"
        with self.assertRaises(ValueError):
            capture(client, BTC, "oi")
        self.assertEqual(client.calls, ["BTC/USDT:USDT"])

    def test_manifest_path_escape_rejected_even_with_updated_local_digest(self):
        src = self.zipped("BTCUSDT-trades-2025-01", f"5,100,2,200,{START},true\n")
        manifest = ingest(src, self.out, "binance-um", BTC, "trades", modeled_delay_ms=1)
        path = self.out / "manifest.json"
        manifest["files"][0]["path"] = "../escape.gz"
        path.write_text(json.dumps(manifest))
        (self.out / "manifest.sha256").write_text(hashlib.sha256(path.read_bytes()).hexdigest())
        with self.assertRaisesRegex(ValueError, "path"):
            list(read_archive(self.out))

    def test_manifest_cannot_mislabel_modeled_time_as_observed_or_forward_unknown_fields(self):
        src = self.zipped("BTCUSDT-trades-2025-01", f"5,100,2,200,{START},true\n")
        manifest = ingest(src, self.out, "binance-um", BTC, "trades", modeled_delay_ms=1)
        path = self.out / "manifest.json"
        for changes in ({"timing": "OBSERVED"}, {"unexpected": "field"}, {"modeledDelayMs": -1}):
            path.write_text(json.dumps(dict(manifest, **changes)))
            (self.out / "manifest.sha256").write_text(hashlib.sha256(path.read_bytes()).hexdigest())
            with self.subTest(changes=changes), self.assertRaises(ValueError):
                read_manifest(self.out)
