import tempfile
import unittest
from pathlib import Path
from cryptography.fernet import InvalidToken
from lifekey import Vault

class Continuity(unittest.TestCase):
    def test_relocation(self):
        with tempfile.TemporaryDirectory() as d:
            a = Path(d)/"body-a"
            b = Path(d)/"body-b"
            v = Vault(a, "test-passphrase-123")
            v.init("Aris")
            identity = v.state["life_id"]
            v.record("memory", {"text": "hello"})
            a.rename(b)
            restored = Vault(b, "test-passphrase-123")
            state = restored.load()
            self.assertEqual(state["life_id"], identity)
            self.assertEqual(state["frames"][-1]["frame"]["payload"]["text"], "hello")
            restored.record("awaken", {})
            self.assertEqual(len(restored.load()["frames"]), 3)
            with self.assertRaises(InvalidToken):
                Vault(b, "wrong").load()
            with self.assertRaises(ValueError):
                restored.init("Other")

if __name__ == "__main__":
    unittest.main()
