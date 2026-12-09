"""Prepare direct-upload room captures and manage the published AI adapter."""
from __future__ import annotations

from contextlib import contextmanager
import hashlib
import json
import os
from pathlib import Path, PurePosixPath
import shutil
import subprocess
import sys
import time
from uuid import UUID
from stat import S_ISLNK
import zipfile

import httpx

from .engine import download, extract
from .execution import run_engine
from .failures import EngineDependencyError, InvalidCapture, InvalidEngineData, retryable_status
from .publication import publish

MAX_CHUNK_BYTES = 128 * 1024 * 1024
MAX_TOTAL_BYTES = 6_000_000_000
MIN_ROOM_FRAMES = 30
MAX_ROOM_FRAMES = 6000
MAX_ROOM_ZIP_ENTRIES = 20_000
ROOM_ENGINE_TIMEOUT_SECONDS = 5 * 60 * 60 - 100
STALE_WORK_AGE_SECONDS = 12 * 60 * 60


@contextmanager
def capture_lock(path):
    """Keep shared ART work for a capture isolated, including retries."""
    if os.name != "posix":
        yield
        return
    import fcntl

    with path.open("a+b") as guard:
        try:
            fcntl.flock(guard, fcntl.LOCK_EX | fcntl.LOCK_NB)
        except BlockingIOError as error:
            raise EngineDependencyError("Capture workspace is in use") from error
        yield


def enough_space(root, size, art_root=None):
    required = size * 5
    return shutil.disk_usage(root).free >= required and (
        art_root is None or (art_root.is_dir() and shutil.disk_usage(art_root).free >= required)
    )


def remove_stale(root, now=None):
    cutoff = (time.time() if now is None else now) - STALE_WORK_AGE_SECONDS
    for folder in root.iterdir():
        if folder.is_symlink() or not folder.is_dir():
            continue
        try:
            if str(UUID(folder.name)) != folder.name or folder.stat().st_mtime >= cutoff:
                continue
        except (ValueError, FileNotFoundError):
            continue
        try:
            marker = folder / ".active"
            if marker.is_file() and marker.stat().st_mtime >= cutoff:
                continue
            with capture_lock(root / (folder.name + ".lock")):
                if folder.is_dir() and folder.stat().st_mtime < cutoff:
                    shutil.rmtree(folder)
        except (EngineDependencyError, FileNotFoundError):
            continue


def manifest_for(value):
    try:
        session = value["captureSession"]
        UUID(session["sessionId"])
        parts, count, frames = session["chunks"], session["chunkCount"], session["frameCount"]
        if type(count) is not int or type(frames) is not int or not 1 <= count <= 60 or not MIN_ROOM_FRAMES <= frames <= MAX_ROOM_FRAMES:
            raise ValueError("Invalid capture totals")
        if len(parts) != count or [p["index"] for p in parts] != list(range(count)):
            raise ValueError("Incomplete ordered chunk list")
        for part in parts:
            sha, size = part["sha256"], part["byteSize"]
            if not isinstance(sha, str) or len(sha) != 64 or any(c not in "0123456789abcdef" for c in sha):
                raise ValueError("Invalid SHA-256")
            if type(size) is not int or not 1 <= size <= MAX_CHUNK_BYTES:
                raise ValueError("Invalid chunk size")
        if sum(p["byteSize"] for p in parts) > MAX_TOTAL_BYTES:
            raise ValueError("Capture exceeds the maximum size")
        return session
    except (KeyError, TypeError, ValueError) as error:
        raise InvalidEngineData("유효하지 않은 방 촬영입니다. 다시 촬영해 주세요.") from error


def valid_file(path, part):
    if not path.is_file() or path.is_symlink() or path.stat().st_size != part["byteSize"]:
        return False
    digest=hashlib.sha256()
    with path.open("rb") as stream:
        while block := stream.read(1024 * 1024):
            digest.update(block)
    return digest.hexdigest()==part["sha256"]


def save_chunk(client, part, path, check):
    if valid_file(path, part):
        return
    temp = path.with_suffix(".part")
    try:
        for attempt in range(3):
            check()
            try:
                grants = client.assignment["input"]["chunkDownloads"]
                grant = next(g for g in grants if g["index"] == part["index"])
                download({"url":grant["url"], "asset":part}, temp, check=check)
                temp.replace(path)
                return
            except httpx.HTTPStatusError as error:
                code = error.response.status_code
                if code not in (401, 403, 404, 410) and not retryable_status(code):
                    raise
                if attempt < 2 and code in (401, 403, 404, 410):
                    client.heartbeat(refresh_urls=True)
            except httpx.RequestError:
                pass
            except ValueError as error:
                if attempt == 2:
                    raise InvalidEngineData("촬영 파일의 무결성 검사에 실패했습니다. 다시 촬영해 주세요.") from error
            if attempt < 2:
                time.sleep(attempt + 1)
        raise EngineDependencyError("Capture chunk storage unavailable")
    finally:
        temp.unlink(missing_ok=True)


def merged_input(client, directory, check):
    manifest = manifest_for(client.assignment["input"])
    chunks = directory.parent / "chunks"
    chunks.mkdir(exist_ok=True)
    unpacked = 0
    for part in manifest["chunks"]:
        path = chunks / f"chunk-{part['index']:04d}.zip"
        save_chunk(client, part, path, check)
        try:
            with zipfile.ZipFile(path) as archive:
                seen = set()
                for item in archive.infolist():
                    name = item.filename
                    normalized = PurePosixPath(name)
                    if (normalized.is_absolute() or ".." in normalized.parts
                            or chr(92) in name or ":" in name or S_ISLNK(item.external_attr >> 16)
                            or item.flag_bits & 1 or normalized in seen):
                        raise InvalidEngineData("Unsafe capture chunk ZIP. Please record the room again.")
                    seen.add(normalized)
                    unpacked += item.file_size
        except zipfile.BadZipFile as error:
            raise InvalidEngineData("촬영 묶음 ZIP이 손상됐습니다. 다시 촬영해 주세요.") from error
    if unpacked >= shutil.disk_usage(directory).free:
        raise EngineDependencyError("Insufficient disk space to merge the capture")
    source = directory / "session.json"
    source.write_text(json.dumps(manifest), encoding="utf-8")
    target = directory / "capture"
    return target, ["-m","dulleobang_ai.capture","merge_chunks","--session",str(source),
                    "--chunks",str(chunks),"--out",str(target)]


def legacy_input(client, directory, check):
    data = client.assignment["input"]
    if "archive" not in data:
        raise InvalidEngineData("원본 방 촬영 ZIP이 필요합니다. 다시 촬영해 주세요.")
    archive = directory / "capture.zip"
    try:
        download(data["archive"], archive, check=check)
        capture = extract(archive, directory / "extracted", max_entries=MAX_ROOM_ZIP_ENTRIES)
        meta_path = capture/"meta.json"
        meta=json.loads(meta_path.read_text(encoding="utf-8"))
        if meta.get("kind")!="room":
            raise ValueError("Expected a room capture")
        meta["captureId"]=str(UUID(data["captureId"]))
        meta_path.write_text(json.dumps(meta),encoding="utf-8")
        return capture
    except (ValueError, KeyError, zipfile.BadZipFile) as error:
        raise InvalidEngineData("유효하지 않은 방 촬영 ZIP입니다. 다시 촬영해 주세요.") from error


def validate_resume(capture):
    try:
        metadata = json.loads((capture / "meta.json").read_text(encoding="utf-8"))
        if not isinstance(metadata, dict):
            raise ValueError("Expected capture metadata")
        if "resumed" not in metadata:
            return metadata
        resumes = metadata["resumed"]
        poses = json.loads((capture / "poses.json").read_text(encoding="utf-8"))
        if not isinstance(resumes, list) or len(resumes) >= len(poses):
            raise ValueError("Invalid resume boundaries")
        frame_ids = {pose["frameId"] for pose in poses[1:]}
        last = -1
        for boundary in resumes:
            if not isinstance(boundary, dict) or boundary.keys() != {"atFrame"}:
                raise ValueError("Expected atFrame")
            frame = boundary["atFrame"]
            if type(frame) is not int or frame <= last or frame not in frame_ids:
                raise ValueError("Invalid atFrame")
            last = frame
        return metadata
    except (OSError, ValueError, KeyError, TypeError) as error:
        raise InvalidCapture("Invalid resumed capture metadata") from error


def run_attempt(args, client, directory, output, started):
    from .pr2 import convert_export

    capture_id = UUID(client.assignment["input"]["captureId"])
    name = "capture_" + capture_id.hex[:8]
    art = Path(os.environ.get("ART", "/data/indoor-ai-poc")).resolve()
    repo = args.pr2_repo.resolve()
    environment = {**os.environ, "ART":str(art), "PYTHONPATH":str(repo)}
    command = ["-m", "dulleobang_ai.run_room", "--capture", name]
    activity = directory.parent / ".active"

    def check():
        activity.touch()
        if client.lost.is_set():
            raise EngineDependencyError("Room job lease expired")
        if time.monotonic() - started >= ROOM_ENGINE_TIMEOUT_SECONDS:
            raise TimeoutError("Room reconstruction exceeded its execution window")

    def run(tail, label):
        check()
        run_engine(environment,directory/f"{label}.log",client.lost,
                   timeout=ROOM_ENGINE_TIMEOUT_SECONDS-(time.monotonic()-started),
                   tick=check, command=[sys.executable,*tail], cwd=repo, ai_codes=True)

    with capture_lock(directory.parent.parent / (directory.parent.name + ".lock")):
        with capture_lock(art / (name + ".backend.lock")):
            published=False
            try:
                client.update_progress(1,"PREPROCESSING")
                if "captureSession" in client.assignment["input"]:
                    capture, merge = merged_input(client,directory,check)
                    run(merge,"merge")
                    metadata = validate_resume(capture)
                    frame_count = client.assignment["input"]["captureSession"]["frameCount"]
                    if type(metadata.get("frameCount")) is not int or metadata["frameCount"] != frame_count:
                        raise InvalidCapture("Room metadata frame count does not match the capture session")
                    metadata["captureId"] = str(capture_id)
                    (capture / "meta.json").write_text(json.dumps(metadata), encoding="utf-8")
                else:
                    capture = legacy_input(client,directory,check)
                client.update_progress(5,"RECONSTRUCTING")
                run([*command,"--capture-dir",str(capture),"--gpu",os.environ.get("GPU_INDEX","0")],"room")
                check()
                convert_export(art/"web/pointmesh"/name/"export",output)
                client.update_progress(96,"UPLOADING")
                publish(client,output)
                published=True
            except InvalidEngineData as error:
                if isinstance(error, InvalidCapture) or "captureSession" not in client.assignment["input"]:
                    raise
                raise InvalidCapture("Invalid chunked room capture") from error
            finally:
                try:
                    with (directory/"cleanup.log").open("wb") as log:
                        process = subprocess.run([sys.executable,*command,"--clean"],
                            cwd=repo,env=environment,timeout=90,stdout=log,stderr=subprocess.STDOUT,check=False)
                    if process.returncode:
                        print("Room cleanup returned",process.returncode,flush=True)
                except (OSError, subprocess.TimeoutExpired):
                    print("Room cleanup could not finish",flush=True)
                for path in (directory/"capture",directory/"extracted"):
                    shutil.rmtree(path,ignore_errors=True)
                (directory/"capture.zip").unlink(missing_ok=True)
                if published:
                    shutil.rmtree(directory.parent/"chunks",ignore_errors=True)
                    shutil.rmtree(output,ignore_errors=True)
                if not client.lost.is_set():
                    activity.touch()
