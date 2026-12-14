"""Genesis portable single-writer life vault. No privileged execution."""
import argparse
import base64
import getpass
import hashlib
import json
import os
import platform
import secrets
import tempfile
import time
from pathlib import Path
from filelock import FileLock
from cryptography.fernet import Fernet
from cryptography.hazmat.primitives.kdf.scrypt import Scrypt
from cryptography.hazmat.primitives.asymmetric.ed25519 import Ed25519PrivateKey

def canonical(obj):
    return json.dumps(obj, sort_keys=True, ensure_ascii=False,
                      separators=(",", ":"), allow_nan=False).encode("utf-8")

def cipher(password, salt):
    key = Scrypt(salt=salt, length=32, n=2**17, r=8, p=1).derive(password.encode())
    return Fernet(base64.urlsafe_b64encode(key))

def atomic_write(path, data):
    fd, tmp = tempfile.mkstemp(dir=path.parent)
    try:
        with os.fdopen(fd, "wb") as f:
            f.write(data)
            f.flush()
            os.fsync(f.fileno())
        os.replace(tmp, path)
        if os.name == "posix":
            d = os.open(path.parent, os.O_RDONLY)
            try:
                os.fsync(d)
            finally:
                os.close(d)
    finally:
        if os.path.exists(tmp):
            os.unlink(tmp)

class Vault:
    def __init__(self, root, password):
        self.root = Path(root)
        self.path = self.root / "life.vault"
        self.password = password
        self.lock = FileLock(str(self.root / ".life.lock"), timeout=5)

    def init(self, name):
        self.root.mkdir(parents=True, exist_ok=True)
        with self.lock:
            if self.path.exists():
                raise ValueError("Life already exists")
            if len(self.password) < 12:
                raise ValueError("Use a passphrase of at least 12 characters")
            key = Ed25519PrivateKey.generate()
            self.salt = secrets.token_bytes(16)
            self.state = {"version": 1, "name": name,
                          "life_id": hashlib.sha256(key.public_key().public_bytes_raw()).hexdigest(),
                          "private_key": key.private_bytes_raw().hex(), "frames": []}
            self.append("genesis", {"name": name})
            self.save()

    def load(self):
        raw = self.path.read_bytes()
        if raw[:4] != b"LK01" or len(raw) < 21:
            raise ValueError("Invalid vault")
        self.salt = raw[4:20]
        self.state = json.loads(cipher(self.password, self.salt).decrypt(raw[20:]))
        if self.state["version"] != 1:
            raise ValueError("Unsupported version")
        key = self.key().public_key()
        if hashlib.sha256(key.public_bytes_raw()).hexdigest() != self.state["life_id"]:
            raise ValueError("Identity mismatch")
        prev = ""
        for i, record in enumerate(self.state["frames"], 1):
            frame = record["frame"]
            digest = hashlib.sha256(canonical(frame)).hexdigest()
            if (frame["seq"] != i or frame["parent"] != prev or
                frame["life_id"] != self.state["life_id"] or digest != record["hash"]):
                raise ValueError("Broken frame chain")
            key.verify(bytes.fromhex(record["signature"]), canonical(frame))
            prev = digest
        return self.state

    def key(self):
        return Ed25519PrivateKey.from_private_bytes(bytes.fromhex(self.state["private_key"]))

    def append(self, kind, payload):
        frames = self.state["frames"]
        frame = {"life_id": self.state["life_id"], "seq": len(frames)+1,
                 "parent": frames[-1]["hash"] if frames else "",
                 "time_ms": time.time_ns()//1000000, "kind": kind, "payload": payload}
        frames.append({"frame": frame, "hash": hashlib.sha256(canonical(frame)).hexdigest(),
                       "signature": self.key().sign(canonical(frame)).hex()})

    def save(self):
        atomic_write(self.path, b"LK01" + self.salt +
                     cipher(self.password, self.salt).encrypt(canonical(self.state)))

    def record(self, kind, payload):
        with self.lock:
            self.load()
            self.append(kind, payload)
            self.save()

def main():
    p = argparse.ArgumentParser(prog="laap")
    p.add_argument("--vault", type=Path, required=True, help="Explicit LifeKey directory")
    sub = p.add_subparsers(dest="cmd", required=True)
    sub.add_parser("init").add_argument("--name", default="Aris")
    for cmd in ("awaken", "sleep", "status", "body-scan", "recall"):
        sub.add_parser(cmd)
    sub.add_parser("remember")
    args = p.parse_args()
    password = getpass.getpass("LifeKey passphrase: ")
    v = Vault(args.vault, password)
    if args.cmd == "init":
        if password != getpass.getpass("Confirm passphrase: "):
            p.error("Passphrases differ")
        v.init(args.name)
        print("Life initialized")
        return
    if args.cmd == "remember":
        v.record("memory", {"text": input("Memory: ")})
    elif args.cmd in ("awaken", "sleep"):
        v.record(args.cmd, {"os": platform.system(), "arch": platform.machine()})
    with v.lock:
        state = v.load()
    if args.cmd == "recall":
        for r in state["frames"]:
            if r["frame"]["kind"] == "memory":
                print(json.dumps(r["frame"]["payload"]["text"], ensure_ascii=False))
    elif args.cmd == "body-scan":
        print(json.dumps({"os": platform.system(), "arch": platform.machine(),
                          "capabilities": ["system.info"], "privileged": False}))
    else:
        print(json.dumps({"life_id": state["life_id"], "name": state["name"],
                          "frames": len(state["frames"])}, ensure_ascii=False))

if __name__ == "__main__":
    main()
