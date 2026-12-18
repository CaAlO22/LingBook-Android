"""真实 HTTP + 临时 SQLite，一组客户端可有相同的可编辑 deviceId。"""
import concurrent.futures
import json
import os
import tempfile
import threading
import unittest
import urllib.error
import urllib.request
from http.server import ThreadingHTTPServer
from unittest.mock import patch

from server import lingji_sync_server as server


class AgentLeaseTest(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.path = os.path.join(temp.name, "test.db")
        self.store = server.SyncStore(self.path)
        self.addCleanup(lambda: self.store.close())
        self.now = 1_800_000_000_000
        clock = patch.object(server, "now_ms", lambda: self.now)
        clock.start()
        self.addCleanup(clock.stop)
        self.handler = type("Handler", (server.SyncHandler,), {"store": self.store, "token": "test"})
        http = ThreadingHTTPServer(("127.0.0.1", 0), self.handler)
        self.addCleanup(http.server_close)
        threading.Thread(target=http.serve_forever, daemon=True).start()
        self.addCleanup(http.shutdown)
        self.url = "http://127.0.0.1:%d/api/sync" % http.server_port

    def call(self, who, op, changes=None, token="test", **extra):
        payload = {"schemaVersion": 7, "deviceId": "same", "changes": changes or {},
                   "agent": dict(instance=who, op=op, **extra)}
        req = urllib.request.Request(self.url, json.dumps(payload).encode(),
                                     {"Authorization": "Bearer " + token, "Content-Type": "application/json"})
        with urllib.request.build_opener(urllib.request.ProxyHandler({})).open(req, timeout=10) as r:
            return json.load(r)

    def test_race_renew_release_and_expiry(self):
        with concurrent.futures.ThreadPoolExecutor(4) as pool:
            winners = [r["agent"]["owner"] for r in pool.map(lambda i: self.call(str(i), "acquire"), range(4))]
        self.assertEqual(len(set(winners)), 1)
        owner = winners[0]
        self.now += 540_000
        self.call(owner, "acquire")
        self.now += 61_000
        self.assertFalse(self.call("B", "begin")["agent"]["active"])
        self.now += 539_000
        b = self.call("B", "begin")["agent"]
        self.assertTrue(b["active"])
        self.assertEqual(b["epoch"], 2)
        self.call(owner, "release")
        self.assertTrue(self.call("B", "observe")["agent"]["active"])
        self.call("B", "release")
        self.assertTrue(self.call("C", "acquire")["agent"]["active"])

    def test_fencing_handoff_and_crash_replay(self):
        source = {"subjects": [{"id": "s", "updatedAt": 1000}]}
        a = self.call("A", "begin", source)["agent"]
        first = dict(epoch=a["epoch"], seq=a["seq"], checkpoint={"dailyDate": "2026-12-14",
                      "lightRev": a["rev"], "dailyRev": a["rev"], "state": {"chatUsed": 1}})
        data = {"agent_memories": [{"id": "m", "content": "green", "updatedAt": 1200}],
                "habits": [{"key": "h", "updatedAt": 1200}]}
        res = self.call("A", "commit", data, **first)
        self.assertTrue(res["agent"]["committed"])
        self.store.close()
        self.store = server.SyncStore(self.path)
        self.handler.store = self.store
        with self.assertRaises(urllib.error.HTTPError) as err:
            self.call("A", "commit", data, **first)
        self.assertEqual(err.exception.code, 412)
        started = self.call("A", "begin")["agent"]
        self.call("B", "take")
        with self.assertRaises(urllib.error.HTTPError) as err:
            self.call("A", "commit", {"agent_memories": [{"id": "stale", "updatedAt": 1600}]},
                      epoch=started["epoch"], seq=started["seq"], checkpoint={})
        self.assertEqual(err.exception.code, 412)
        late = {"fragments": [{"id": "offline", "updatedAt": 1}]}
        b = self.call("B", "begin", late)
        self.assertEqual(b["rev"], res["rev"] + 1)
        self.assertEqual(b["agent"]["checkpoint"], first["checkpoint"])
        self.assertEqual(b["agent"]["inputs"], [[b["rev"], "fragments", "offline", 1]])
        self.assertEqual(b["changes"]["agent_memories"], data["agent_memories"])
        self.assertEqual(b["changes"]["habits"], data["habits"])

    def test_replayed_content_is_not_new_and_preference_can_take_idle_lease(self):
        source = {"subjects": [{"id": "s", "updatedAt": 1000}]}
        first = self.call("A", "acquire", source)
        second = self.call("B", "prefer", source)
        self.assertEqual(first["rev"], second["rev"])
        self.assertTrue(second["agent"]["active"])

    def test_renewal_does_not_extend_old_job(self):
        a = self.call("A", "begin")["agent"]
        self.now += 540_000
        self.call("A", "acquire")
        self.now += 60_001
        with self.assertRaises(urllib.error.HTTPError) as err:
            self.call("A", "commit", epoch=a["epoch"], seq=a["seq"], checkpoint={})
        self.assertEqual(err.exception.code, 412)
        self.assertTrue(self.call("B", "prefer")["agent"]["active"])

    def test_auth_and_reset(self):
        with self.assertRaises(urllib.error.HTTPError) as err:
            self.call("A", "take", token="bad")
        self.assertEqual(err.exception.code, 401)
        a = self.call("A", "begin")["agent"]
        self.store.reset(["agent_memories"])
        b = self.call("A", "begin")["agent"]
        self.assertGreater(b["epoch"], a["epoch"])
        self.assertEqual(b["checkpoint"], {})

    def test_preference_protects_inflight_work_and_does_not_stall(self):
        self.call("A", "begin")
        self.assertFalse(self.call("B", "prefer")["agent"]["active"])
        self.call("A", "release")
        self.assertFalse(self.call("C", "acquire")["agent"]["active"])
        self.now += 600_001
        self.assertTrue(self.call("C", "acquire")["agent"]["active"])
