import hashlib
import io
import json
import os
from pathlib import Path
from tempfile import TemporaryDirectory
from threading import Event
from types import SimpleNamespace
import unittest
from unittest.mock import Mock, patch
from uuid import uuid4
import zipfile

import httpx
from ai_worker import room
from ai_worker.failures import InvalidEngineData
from capture_verifier.server import BUCKET, verify


class ChunkInputTest(unittest.TestCase):
    def setUp(self):
        self.session = str(uuid4())
        self.data = b"capture data"
        self.part = {"index": 0, "byteSize": len(self.data), "sha256": hashlib.sha256(self.data).hexdigest()}
        self.manifest = {"sessionId": self.session, "chunkCount": 1, "frameCount": 12, "chunks": [self.part]}

    def test_manifest_rejects_missing_or_unordered_chunks(self):
        self.assertEqual(room.manifest_for({"captureSession": self.manifest}), self.manifest)
        for manifest in (dict(self.manifest, chunkCount=2), dict(self.manifest, chunks=[dict(self.part, index=1)])):
            with self.assertRaises(InvalidEngineData):
                room.manifest_for({"captureSession": manifest})

    def test_refresh_expired_url_and_reuse_download(self):
        client = Mock()
        route = [{"index": 0, "url": "https://storage.googleapis.com/expired"}]
        client.assignment = {"input": {"chunkDownloads": route}}

        def refresh(**_):
            route[0]["url"] = "https://storage.googleapis.com/current"

        def download(grant, target, check):
            request = httpx.Request("GET", grant["url"])
            if grant["url"].endswith("/expired"):
                raise httpx.HTTPStatusError("expired", request=request, response=httpx.Response(403))
            target.write_bytes(self.data)

        client.heartbeat.side_effect = refresh
        with TemporaryDirectory() as tmp, patch.object(room, "download", side_effect=download) as fetch, patch.object(room.time, "sleep"):
            target = Path(tmp) / "chunk-0000.zip"
            room.save_chunk(client, self.part, target, lambda: None)
            room.save_chunk(client, self.part, target, lambda: None)
            self.assertEqual(target.read_bytes(), self.data)
            self.assertEqual(fetch.call_count, 2)
        client.heartbeat.assert_called_once_with(refresh_urls=True)

    def test_reject_bad_hash_without_leaving_partial_file(self):
        client = Mock()
        client.assignment = {"input": {"chunkDownloads": [{"index": 0, "url": "https://storage.googleapis.com/test"}]}}
        with TemporaryDirectory() as tmp, patch.object(room, "download", side_effect=ValueError("SHA")), patch.object(room.time, "sleep"):
            path = Path(tmp) / "chunk-0000.zip"
            with self.assertRaises(InvalidEngineData):
                room.save_chunk(client, self.part, path, lambda: None)
            self.assertEqual(list(Path(tmp).iterdir()), [])

    def test_merge_engine_upload_cleanup_order(self):
        memory = io.BytesIO()
        with zipfile.ZipFile(memory, "w") as archive:
            archive.writestr("meta.json", "{}")
        blob = memory.getvalue()
        part = dict(self.part, byteSize=len(blob), sha256=hashlib.sha256(blob).hexdigest())
        client = Mock(lost=Event())
        client.assignment = {"input": {"captureId": self.session,
            "captureSession": dict(self.manifest, chunks=[part]),
            "chunkDownloads": [{"index": 0, "url": "https://storage.googleapis.com/chunk"}]}}
        steps = []

        def engine(*_args, command, **_kwargs):
            steps.append(command[2])
            if command[2] == "dulleobang_ai.capture":
                manifest_file = Path(command[command.index("--session") + 1])
                self.assertEqual(json.loads(manifest_file.read_text()), dict(self.manifest, chunks=[part]))

        def clean(command, **_kwargs):
            steps.append(command[-1])
            return SimpleNamespace(returncode=0)

        for failure in (False, True):
            steps.clear()
            with TemporaryDirectory() as tmp:
                root = Path(tmp)
                directory = root / str(uuid4()) / "attempt"
                directory.mkdir(parents=True)
                args = SimpleNamespace(pr2_repo=root)
                with patch.dict(os.environ, {"ART": str(root)}), patch.object(room, "run_engine", side_effect=engine), patch.object(room, "download", side_effect=lambda _g, p, **_k: p.write_bytes(blob)), patch("ai_worker.pr2.convert_export", side_effect=lambda *_a: steps.append("convert")), patch.object(room, "publish", side_effect=lambda *_: steps.append("publish")), patch.object(room.subprocess, "run", side_effect=clean):
                    if failure:
                        with patch("ai_worker.pr2.convert_export", side_effect=ValueError("bad export")):
                            with self.assertRaises(ValueError):
                                room.run_attempt(args, client, directory, directory / "output", room.time.monotonic())
                    else:
                        room.run_attempt(args, client, directory, directory / "output", room.time.monotonic())
                middle = [] if failure else ["convert", "publish"]
                self.assertEqual(steps, ["dulleobang_ai.capture", "dulleobang_ai.run_room", *middle, "--clean"])
                self.assertEqual((directory.parent / "chunks").exists(), failure)

    def test_merge_rejects_zip_paths_outside_capture(self):
        client = Mock()
        client.assignment = {"input": {"captureSession": self.manifest}}

        def save(_client, _part, path, _check):
            with zipfile.ZipFile(path, "w") as archive:
                archive.writestr("../escape", b"bad path")

        with TemporaryDirectory() as tmp, patch.object(room, "save_chunk", side_effect=save):
            attempt = Path(tmp) / "attempt"
            attempt.mkdir()
            with self.assertRaises(InvalidEngineData):
                room.merged_input(client, attempt, lambda: None)

    def test_disk_and_stale_folders(self):
        with TemporaryDirectory() as tmp:
            root = Path(tmp)
            old, fresh = root / str(uuid4()), root / str(uuid4())
            old.mkdir()
            fresh.mkdir()
            now = room.time.time()
            os.utime(old, (now - 21_601, now - 21_601))
            room.remove_stale(root, now)
            self.assertFalse(old.exists())
            self.assertTrue(fresh.exists())
            self.assertFalse(room.enough_space(root, 100, root / "unmounted"))
            with patch.object(room.shutil, "disk_usage", return_value=SimpleNamespace(free=49)):
                self.assertFalse(room.enough_space(root, 10))

    def test_verifier_reads_only_signed_bucket_capture_objects(self):
        opener = Mock()
        opener.open.return_value = io.BytesIO(self.data)
        url = f"https://storage.googleapis.com/{BUCKET}/captures/{uuid4()}/{self.session}/chunk-0000.zip?X-Goog-Signature=abc"
        self.assertEqual(verify(url, len(self.data), opener),
                         {"byteSize": len(self.data), "sha256": self.part["sha256"]})
        opener.reset_mock()
        for bad in (url.replace("storage.googleapis.com", "localhost"),
                    url.replace("/captures/", "/results/"), url.split("?")[0]):
            with self.assertRaises(ValueError):
                verify(bad, len(self.data), opener)
        opener.open.assert_not_called()


if __name__ == "__main__":
    unittest.main()
