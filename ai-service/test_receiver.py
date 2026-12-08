import hashlib
import hmac
import sys
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent.parent / "tools"))
from webhook_receiver import verify  # noqa: E402

def test_signature_and_replay_window():
    sig = "v1=" + hmac.new(b"s", b"1000.{}", hashlib.sha256).hexdigest()
    assert verify("s", "1000", b"{}", sig, now=1000)
    assert not verify("s", "1000", b"{ }", sig, now=1000)
    assert not verify("s", "1000", b"{}", sig, now=2000)
    assert not verify("other", "1000", b"{}", sig, now=1000)
