"""Hash capture objects from a private, IAM-authenticated Cloud Run service."""
import hashlib
import json
import os
import re
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import parse_qs, urlsplit
from urllib.request import HTTPRedirectHandler, build_opener

BUCKET = os.environ.get("GCS_BUCKET", "dulleobang-capstone-files")
MAX_BYTES = 128 * 1024 * 1024
UUID = r"[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}"


class NoRedirect(HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        return None


def verify(url, expected, opener=None):
    parts = urlsplit(url)
    key = rf"/{re.escape(BUCKET)}/captures/{UUID}/{UUID}/chunk-[0-9]{{4}}\.zip"
    if (parts.scheme != "https" or parts.netloc != "storage.googleapis.com"
            or not re.fullmatch(key, parts.path)
            or "X-Goog-Signature" not in parse_qs(parts.query)
            or not isinstance(expected, int) or isinstance(expected, bool) or not 1 <= expected <= MAX_BYTES):
        raise ValueError("Invalid object reference")
    size, digest = 0, hashlib.sha256()
    with (opener or build_opener(NoRedirect())).open(url, timeout=35) as response:
        while block := response.read(1024 * 1024):
            size += len(block)
            if size > expected:
                return {"byteSize": size, "sha256": ""}
            digest.update(block)
    return {"byteSize": size, "sha256": digest.hexdigest()}


class Handler(BaseHTTPRequestHandler):
    def log_message(self, *_args):
        pass

    def reply(self, status, value):
        payload = json.dumps(value).encode()
        self.send_response(status)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(payload)))
        self.end_headers()
        self.wfile.write(payload)

    def do_POST(self):
        if self.path != "/verify":
            return self.reply(404, {"code": "NOT_FOUND"})
        try:
            length = int(self.headers.get("Content-Length", "0"))
            if not 1 <= length <= 4096:
                raise ValueError("Invalid request size")
            body = json.loads(self.rfile.read(length))
            result = verify(body["url"], body["byteSize"])
        except (KeyError, ValueError, TypeError):
            return self.reply(400, {"code": "INVALID_REQUEST"})
        except OSError:
            return self.reply(503, {"code": "GCS_UNAVAILABLE"})
        self.reply(200, result)


if __name__ == "__main__":
    ThreadingHTTPServer(("0.0.0.0", int(os.environ.get("PORT", "8080"))), Handler).serve_forever()