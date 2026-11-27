import json
import os
import tempfile
from contextlib import contextmanager
from fcntl import flock, LOCK_EX
from hashlib import sha256
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
HOME = Path(os.environ.get("LAB_HOME", ROOT / ".local/lab")).resolve()


def read(path, default=None):
    return json.loads(path.read_text()) if path.exists() else default


def save(path, value):
    path.parent.mkdir(parents=True, exist_ok=True)
    with tempfile.NamedTemporaryFile("w", dir=path.parent, delete=False) as tmp:
        json.dump(value, tmp, ensure_ascii=False, indent=2)
    os.replace(tmp.name, path)


def digest(value):
    return sha256(value.encode()).hexdigest()


@contextmanager
def locked(path):
    path.parent.mkdir(parents=True, exist_ok=True)
    with path.open("a") as stream:
        flock(stream, LOCK_EX)
        yield
