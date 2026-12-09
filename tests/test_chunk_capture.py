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
from ai_worker.failures import InvalidCapture, InvalidEngineData, failure_for


class ChunkInputTest(unittest.TestCase):
    def setUp(self):
        self.session = str(uuid4())
        self.data = b"capture data"
        self.part = {"index": 0, "byteSize": len(self.data), "sha256": hashlib.sha256(self.data).hexdigest()}
        self.manifest = {"sessionId": self.session, "chunkCount": 1, "frameCount": 2000, "chunks": [self.part]}

    def test_manifest_rejects_missing_or_unordered_chunks(self):
        self.assertEqual(room.manifest_for({"captureSession": self.manifest}), self.manifest)
        for manifest in (dict(self.manifest, chunkCount=2), dict(self.manifest, frameCount=6001),
                         dict(self.manifest, chunks=[dict(self.part, index=1)])):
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
            self.assertGreater(_kwargs["timeout"], 0)
            self.assertLessEqual(_kwargs["timeout"], 2 * 60 * 60 - 100)
            steps.append(command[2])
            if command[2] == "dulleobang_ai.capture":
                manifest_file = Path(command[command.index("--session") + 1])
                self.assertEqual(json.loads(manifest_file.read_text()), dict(self.manifest, chunks=[part]))
                capture = Path(command[command.index("--out") + 1])
                capture.mkdir()
                (capture / "meta.json").write_text(json.dumps(
                    {"frameCount": self.manifest["frameCount"], "captureId": str(uuid4())}))
            else:
                capture = Path(command[command.index("--capture-dir") + 1])
                self.assertEqual(json.loads((capture / "meta.json").read_text())["captureId"], self.session)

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
                                room.run_attempt(args, client, directory, directory / "output", room.time.monotonic() - 3 * 60 * 60)
                    else:
                        room.run_attempt(args, client, directory, directory / "output", room.time.monotonic() - 3 * 60 * 60)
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
            old, recent, active = (root / str(uuid4()) for _ in range(3))
            for folder in (old, recent, active):
                folder.mkdir()
            now = room.time.time()
            marker = active / ".active"
            marker.touch()
            for folder in (old, active):
                os.utime(folder, (now - 43_201, now - 43_201))
            os.utime(recent, (now - 25_200, now - 25_200))
            room.remove_stale(root, now)
            self.assertFalse(old.exists())
            self.assertTrue(recent.exists())
            self.assertTrue(active.exists())
            self.assertFalse(room.enough_space(root, 100, root / "unmounted"))
            with patch.object(room.shutil, "disk_usage", return_value=SimpleNamespace(free=49)):
                self.assertFalse(room.enough_space(root, 10))

    def test_merged_capture_resume_boundaries_are_frame_ids(self):
        with TemporaryDirectory() as tmp:
            capture = Path(tmp)
            (capture / "poses.json").write_text(json.dumps([{"frameId": i} for i in (0, 1840, 1860)]))
            meta = capture / "meta.json"
            meta.write_text(json.dumps({"resumed": [{"atFrame": 1840}, {"atFrame": 1860}]}))
            room.validate_resume(capture)
            for bad in (True, [{"atFrame": 0}], [{"atFrame": 1839}],
                        [{"atFrame": 1860}, {"atFrame": 1840}]):
                meta.write_text(json.dumps({"resumed": bad}))
                with self.assertRaises(InvalidCapture) as error:
                    room.validate_resume(capture)
                code, _, retryable = failure_for(error.exception, "ROOM_RECONSTRUCTION")
                self.assertEqual((code, retryable), ("INVALID_CAPTURE", False))


if __name__ == "__main__":
    unittest.main()
