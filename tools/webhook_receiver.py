"""Local test receiver. Verifies the signature and ignores repeated delivery IDs. Not for production."""
import hashlib, hmac, json, time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

def verify(secret, timestamp, body, signature, now=None):
    if not secret or not timestamp or not timestamp.isdigit() or not signature:
        return False
    if abs((now or time.time()) - int(timestamp)) > 300:
        return False
    expected = "v1=" + hmac.new(secret.encode(), timestamp.encode() + b"." + body, hashlib.sha256).hexdigest()
    return hmac.compare_digest(expected, signature)

STATE = {"secret": None, "events": {}, "rejected": 0}

class Handler(BaseHTTPRequestHandler):
    def reply(self, code, body=b""):
        self.send_response(code)
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def do_GET(self):
        self.reply(200, json.dumps({"events": list(STATE["events"].values()), "rejected": STATE["rejected"]}).encode())

    def do_POST(self):
        length = min(int(self.headers.get("Content-Length", 0)), 65536)
        body = self.rfile.read(length)
        if self.path == "/secret":
            STATE["secret"] = body.decode()
            return self.reply(204)
        if not verify(STATE["secret"], self.headers.get("X-MeterMind-Timestamp"), body, self.headers.get("X-MeterMind-Signature")):
            STATE["rejected"] += 1
            return self.reply(401)
        STATE["events"][self.headers.get("X-MeterMind-Delivery")] = json.loads(body)
        self.reply(204)

if __name__ == "__main__":
    ThreadingHTTPServer(("0.0.0.0", 9000), Handler).serve_forever()
