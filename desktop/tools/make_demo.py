"""Regenerate the synthetic demo without microphone, personal files, or cloud input."""
from pathlib import Path
import sys
import uuid

ROOT = Path(__file__).resolve().parents[1]
sys.path[:0] = [str(ROOT), str(ROOT / "tests")]
from gui_smoke import make_fixture

if __name__ == "__main__":
    target = ROOT / "resources" / "demo.zip"
    target.parent.mkdir(parents=True, exist_ok=True)
    pending = target.with_name(".demo-" + uuid.uuid4().hex + ".zip")
    try:
        make_fixture(pending)
        pending.replace(target)
    finally:
        pending.unlink(missing_ok=True)
    print(target)
