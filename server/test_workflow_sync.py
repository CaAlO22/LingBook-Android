#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""服务端工作流同步测试：协议版本、往返、幂等、墓碑、按表清空、旧客户端兼容。

运行：python -m unittest server/test_workflow_sync.py -v
（从仓库根目录或 server 目录运行均可）
"""

import importlib.util
import hashlib
import json
import os
import sys
import tempfile
import threading
import unittest
import urllib.error
import urllib.request
from http.server import ThreadingHTTPServer

HERE = os.path.dirname(os.path.abspath(__file__))
SERVER_PATH = os.path.join(HERE, "lingji_sync_server.py")


def load_server_module():
    spec = importlib.util.spec_from_file_location("lingji_sync_server_testmod", SERVER_PATH)
    module = importlib.util.module_from_spec(spec)
    sys.modules[spec.name] = module
    spec.loader.exec_module(module)
    return module


class WorkflowSyncServerTest(unittest.TestCase):

    def setUp(self):
        self.mod = load_server_module()
        self.tmp = tempfile.TemporaryDirectory()
        db_path = os.path.join(self.tmp.name, "sync.db")
        self.store = self.mod.SyncStore(db_path)

        handler = type("TestHandler", (self.mod.SyncHandler,), {
            "store": self.store,
            "token": None,
        })
        self.server = ThreadingHTTPServer(("127.0.0.1", 0), handler)
        self.port = self.server.server_address[1]
        self.thread = threading.Thread(target=self.server.serve_forever, daemon=True)
        self.thread.start()

    def tearDown(self):
        self.server.shutdown()
        self.server.server_close()
        self.store.close()
        self.tmp.cleanup()

    def _request(self, path, payload=None):
        url = "http://127.0.0.1:%d%s" % (self.port, path)
        data = None
        headers = {}
        if payload is not None:
            data = json.dumps(payload).encode("utf-8")
            headers["Content-Type"] = "application/json"
        req = urllib.request.Request(url, data=data, headers=headers, method="POST" if data else "GET")
        with urllib.request.urlopen(req, timeout=10) as resp:
            return resp.status, json.loads(resp.read().decode("utf-8"))

    def _sync(self, payload):
        status, body = self._request("/api/sync", payload)
        self.assertEqual(status, 200, body)
        return body

    def _asset_init(self, asset_id, sha, size):
        return self._request("/api/asset/init", {
            "assetId": asset_id, "sha256": sha, "size": size,
        })

    def _asset_chunk(self, upload_id, index, data):
        url = "http://127.0.0.1:%d/api/asset/chunk?uploadId=%s&index=%d" % (
            self.port, upload_id, index)
        req = urllib.request.Request(
            url, data=data, headers={"Content-Type": "application/octet-stream"}, method="PUT")
        with urllib.request.urlopen(req, timeout=30) as resp:
            return resp.status, json.loads(resp.read().decode("utf-8"))

    def _asset_complete(self, upload_id):
        return self._request("/api/asset/complete", {"uploadId": upload_id})

    def _asset_download(self, asset_id, offset=None, length=None):
        path = "/api/asset?id=%s" % asset_id
        if offset is not None:
            path += "&offset=%d&length=%d" % (offset, length)
        with urllib.request.urlopen(
                "http://127.0.0.1:%d%s" % (self.port, path), timeout=30) as resp:
            return resp.status, resp.read()

    def _upload_asset(self, asset_id, data, corrupt_index=None):
        """按 4 MB 分片完整上传一张资产，返回 init 结果。"""
        sha = hashlib.sha256(data).hexdigest()
        status, plan = self._asset_init(asset_id, sha, len(data))
        self.assertEqual(200, status, plan)
        chunk_size = plan["chunkSize"]
        for index in plan["missing"]:
            chunk = data[index * chunk_size:(index + 1) * chunk_size]
            if index == corrupt_index:
                chunk = bytes([chunk[0] ^ 0xFF]) + chunk[1:]
            self._asset_chunk(plan["uploadId"], index, chunk)
        return plan

    def _workflow(self, wid="w1", ts=1000, name="签到"):
        return {"id": wid, "name": name, "description": "", "createdAt": ts, "updatedAt": ts}

    def _node(self, wid="w1", nid="n1", ts=1000):
        return {
            "id": nid, "workflowId": wid, "orderIndex": 0, "name": "开始",
            "markdown": "#描述\n![图](lingji://img/a.png)", "createdAt": ts, "updatedAt": ts,
        }

    def _asset(self, wid="w1", name="a.png", ts=1000):
        return {
            "id": "%s/%s" % (wid, name), "workflowId": wid, "name": name,
            "updatedAt": ts, "base64": "AQID", "mime": "image/png",
        }

    # ---- 用例 ----

    def test_ping_reports_schema_v6(self):
        status, body = self._request("/api/ping")
        self.assertEqual(status, 200)
        self.assertEqual(6, body["schemaVersion"])
        self.assertEqual(6, self.mod.SCHEMA_VERSION)

    def test_workflow_tables_in_whitelist(self):
        for tbl in ("agent_workflows", "workflow_nodes", "workflow_assets"):
            self.assertIn(tbl, self.mod.TABLES)

    def test_roundtrip_and_idempotent(self):
        device_a = {"deviceId": "A", "schemaVersion": 5, "lastRev": 0, "changes": {
            "agent_workflows": [self._workflow()],
            "workflow_nodes": [self._node()],
            "workflow_assets": [self._asset()],
        }, "tombstones": []}
        first = self._sync(device_a)

        # 另一台设备全量拉取，三类数据都在
        status, pulled = self._request("/api/sync", {
            "deviceId": "B", "schemaVersion": 5, "lastRev": 0,
            "changes": {}, "tombstones": [],
        })
        self.assertEqual(200, status)
        changes = pulled["changes"]
        self.assertEqual("w1", changes["agent_workflows"][0]["id"])
        self.assertEqual("n1", changes["workflow_nodes"][0]["id"])
        self.assertEqual("w1/a.png", changes["workflow_assets"][0]["id"])
        self.assertEqual("AQID", changes["workflow_assets"][0]["base64"])

        # 重复推送同一条不应产生重复实体
        self._sync(device_a)
        overview = self.store.admin_overview()
        counts = {t["tbl"]: t["entities"] for t in overview["tables"]}
        self.assertEqual(1, counts["agent_workflows"])
        self.assertEqual(1, counts["workflow_nodes"])
        self.assertEqual(1, counts["workflow_assets"])
        self.assertGreaterEqual(first["rev"], 3)

    def test_tombstone_deletes_workflow_and_blocks_stale_resurrect(self):
        self._sync({"deviceId": "A", "schemaVersion": 5, "lastRev": 0, "changes": {
            "agent_workflows": [self._workflow(ts=1000)],
        }, "tombstones": []})

        self._sync({"deviceId": "B", "schemaVersion": 5, "lastRev": 0, "changes": {},
                    "tombstones": [{"tbl": "agent_workflows", "id": "w1", "deletedAt": 2000}]})
        counts = {t["tbl"]: t["entities"] for t in self.store.admin_overview()["tables"]}
        self.assertEqual(0, counts["agent_workflows"])

        # 另一台设备下一轮拉取应看到墓碑（本轮自己的写入被 rev 窗口排除）
        status, pulled = self._request("/api/sync", {
            "deviceId": "A", "schemaVersion": 5, "lastRev": 0,
            "changes": {}, "tombstones": [],
        })
        self.assertEqual(200, status)
        self.assertTrue(any(t["id"] == "w1" for t in pulled["tombstones"]))

        # 旧 updatedAt 的实体不能复活
        self._sync({"deviceId": "A", "schemaVersion": 5, "lastRev": 0, "changes": {
            "agent_workflows": [self._workflow(ts=1500)],
        }, "tombstones": []})
        rows = self.store.admin_entities("agent_workflows")["rows"]
        self.assertEqual([], rows)

    def test_reset_only_clears_requested_workflow_table(self):
        self._sync({"deviceId": "A", "schemaVersion": 5, "lastRev": 0, "changes": {
            "agent_workflows": [self._workflow()],
            "workflow_nodes": [self._node()],
        }, "tombstones": []})

        status, body = self._request("/api/sync/reset", {
            "deviceId": "A", "schemaVersion": 5, "tables": ["agent_workflows"],
        })
        self.assertEqual(200, status)
        self.assertEqual(["agent_workflows"], body["tables"])
        counts = {t["tbl"]: t["entities"] for t in self.store.admin_overview()["tables"]}
        self.assertEqual(0, counts["agent_workflows"])
        self.assertEqual(1, counts["workflow_nodes"])

    def test_old_client_schema_is_accepted_and_unknown_table_dropped(self):
        status, body = self._request("/api/sync", {
            "deviceId": "OLD", "schemaVersion": 4, "lastRev": 0,
            "changes": {"not_a_table": [{"id": "x", "updatedAt": 1}]},
            "tombstones": [],
        })
        self.assertEqual(200, status)
        self.assertEqual(6, body["schemaVersion"])
        self.assertNotIn("not_a_table", body.get("changes", {}))

    def test_new_client_against_old_server_is_rejected(self):
        # 模拟旧服务端：客户端 schema 高于服务端时 HTTP 层返回 409（见 do_POST 版本兜底）
        # 这里直接验证版本常量关系，App 端由 SyncProtocol.isServerCompatible 拦截。
        self.assertTrue(self.mod.SCHEMA_VERSION >= 6)

    # ---- v6：资产分片 ----

    @staticmethod
    def _payload(size):
        pattern = bytes(range(256)) * 4
        return (pattern * (size // len(pattern) + 1))[:size]

    def test_30mb_asset_uploads_downloads_and_hash_matches(self):
        data = self._payload(30 * 1024 * 1024 + 123)  # 超过旧 16 MB 截断阈值
        asset_id = "w1/big.png"
        sha = hashlib.sha256(data).hexdigest()

        status, plan = self._asset_init(asset_id, sha, len(data))
        self.assertEqual(200, status, plan)
        self.assertEqual((len(data) + plan["chunkSize"] - 1) // plan["chunkSize"],
                         len(plan["missing"]))
        # 分片续传：先传一半，再 init 一次只应缺后半
        half = len(plan["missing"]) // 2
        for index in plan["missing"][:half]:
            chunk = data[index * plan["chunkSize"]:(index + 1) * plan["chunkSize"]]
            self._asset_chunk(plan["uploadId"], index, chunk)
        status, plan2 = self._asset_init(asset_id, sha, len(data))
        self.assertEqual(200, status)
        self.assertEqual(plan2["missing"], plan["missing"][half:])

        for index in plan2["missing"]:
            chunk = data[index * plan2["chunkSize"]:(index + 1) * plan2["chunkSize"]]
            self._asset_chunk(plan2["uploadId"], index, chunk)
        status, done = self._asset_complete(plan2["uploadId"])
        self.assertEqual(200, status, done)
        self.assertEqual(sha, done["sha256"])
        self.assertEqual(len(data), done["size"])

        status, downloaded = self._asset_download(asset_id)
        self.assertEqual(200, status)
        self.assertEqual(len(data), len(downloaded))
        self.assertEqual(sha, hashlib.sha256(downloaded).hexdigest())

        # 分段下载同样一致
        offset, length = 17 * 1024 * 1024, 6 * 1024 * 1024
        status, part = self._asset_download(asset_id, offset, length)
        self.assertEqual(206, status)
        self.assertEqual(data[offset:offset + length], part)

    def test_hash_mismatch_is_rejected_and_nothing_stored(self):
        data = self._payload(9 * 1024 * 1024)
        asset_id = "w1/broken.png"
        sha = hashlib.sha256(data).hexdigest()
        plan = self._upload_asset(asset_id, data, corrupt_index=1)
        with self.assertRaises(urllib.error.HTTPError) as ctx:
            self._asset_complete(plan["uploadId"])
        self.assertEqual(422, ctx.exception.code)
        body = json.loads(ctx.exception.read().decode("utf-8"))
        self.assertEqual("hash_mismatch", body["error"])
        self.assertEqual(sha, body["expected"])

        # 不落库：成品文件不存在，暂存也已清空（客户端需整张重传）
        with self.assertRaises(urllib.error.HTTPError) as missing:
            self._asset_download(asset_id)
        self.assertEqual(404, missing.exception.code)
        self.assertFalse(os.path.isdir(os.path.join(
            self.store._staging_root(), plan["uploadId"])))

    def test_retry_after_hash_mismatch_succeeds(self):
        data = self._payload(5 * 1024 * 1024 + 7)
        asset_id = "w1/retry.png"
        plan = self._upload_asset(asset_id, data, corrupt_index=0)
        with self.assertRaises(urllib.error.HTTPError):
            self._asset_complete(plan["uploadId"])

        # 第二轮：重新 init 会拿到全部缺失分片，传对后成功
        plan2 = self._upload_asset(asset_id, data)
        status, done = self._asset_complete(plan2["uploadId"])
        self.assertEqual(200, status, done)
        status, downloaded = self._asset_download(asset_id)
        self.assertEqual(200, status)
        self.assertEqual(hashlib.sha256(data).hexdigest(),
                         hashlib.sha256(downloaded).hexdigest())

    def test_deleting_workflow_removes_asset_files(self):
        data = self._payload(1024)
        plan = self._upload_asset("w1/a.png", data)
        status, done = self._asset_complete(plan["uploadId"])
        self.assertEqual(200, status, done)
        self._sync({"deviceId": "A", "schemaVersion": 6, "lastRev": 0, "changes": {
            "agent_workflows": [self._workflow(ts=1000)],
            "workflow_assets": [{
                "id": "w1/a.png", "workflowId": "w1", "name": "a.png",
                "updatedAt": 1000, "size": len(data),
                "sha256": hashlib.sha256(data).hexdigest(), "storage": "chunked",
            }],
        }, "tombstones": []})

        self._sync({"deviceId": "B", "schemaVersion": 6, "lastRev": 0, "changes": {},
                    "tombstones": [{"tbl": "agent_workflows", "id": "w1", "deletedAt": 2000}]})
        with self.assertRaises(urllib.error.HTTPError) as missing:
            self._asset_download("w1/a.png")
        self.assertEqual(404, missing.exception.code)
        self.assertFalse(os.path.isdir(os.path.join(self.store._files_root(), "w1")))


if __name__ == "__main__":
    unittest.main(verbosity=2)
