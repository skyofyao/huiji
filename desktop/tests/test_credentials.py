"""WinCred API contract tests. Integration uses a unique synthetic target only."""
import ctypes
import json
import os
import unittest
from unittest import mock
import uuid

from huiji import credentials as cred


class FakeApi:
    def __init__(self):
        self.saved = None
        self.buffers = []
        self.freed = 0

    def CredWriteW(self, pointer, flags):
        row = ctypes.cast(pointer, ctypes.POINTER(cred._CREDENTIALW)).contents
        self.saved = {"target": row.TargetName, "type": row.Type, "persist": row.Persist,
                      "blob": ctypes.string_at(row.CredentialBlob, row.CredentialBlobSize)}
        return 1

    def CredReadW(self, target, type_, flags, out):
        if self.saved is None:
            ctypes.set_last_error(1168)
            return 0
        blob = (ctypes.c_ubyte * len(self.saved["blob"])).from_buffer_copy(self.saved["blob"])
        row = cred._CREDENTIALW()
        row.CredentialBlobSize = len(blob)
        row.CredentialBlob = ctypes.cast(blob, ctypes.POINTER(ctypes.c_ubyte))
        pointer = ctypes.pointer(row)
        self.buffers.append((blob, row, pointer))
        ctypes.cast(out, ctypes.POINTER(ctypes.POINTER(cred._CREDENTIALW)))[0] = pointer
        return 1

    def CredFree(self, pointer):
        self.freed += 1
        self.assert_zero = ctypes.string_at(pointer.contents.CredentialBlob, pointer.contents.CredentialBlobSize)

    def CredDeleteW(self, target, type_, flags):
        if self.saved is None:
            ctypes.set_last_error(1168)
            return 0
        self.saved = None
        return 1


@unittest.skipUnless(os.name == "nt", "ctypes Windows last-error support required")
class CredentialTests(unittest.TestCase):
    def test_validation_and_repr_do_not_disclose_credentials(self):
        item = cred.Credentials("app-test", "key-test", "secret-test")
        for value in ("app-test", "key-test", "secret-test"):
            self.assertNotIn(value, repr(item))
        for values in (("", "key", "secret"), ("app", "bad\nkey", "secret"), ("app", "key", "x" * 513)):
            with self.assertRaises(cred.CredentialError):
                cred.Credentials(*values)

    def test_mock_roundtrip_persistence_free_and_no_file(self):
        api = FakeApi()
        with mock.patch.object(cred, "_api", return_value=api):
            self.assertFalse(cred.is_configured())
            self.assertIsNone(cred.load_credentials())
            cred.save_credentials("app-test", "key-test", "secret-test")
            self.assertEqual(api.saved["type"], 1)
            self.assertEqual(api.saved["persist"], 2)
            self.assertEqual(api.saved["target"], cred.TARGET_NAME)
            self.assertTrue(cred.is_configured())
            item = cred.load_credentials()
            self.assertEqual((item.app_id, item.api_key, item.api_secret), ("app-test", "key-test", "secret-test"))
            self.assertEqual(api.freed, 2)
            self.assertEqual(api.assert_zero, b"\0" * len(api.saved["blob"]))
            self.assertTrue(cred.delete_credentials())
            self.assertFalse(cred.delete_credentials())

    def test_corrupt_blob_is_safe_and_freed(self):
        api = FakeApi()
        api.saved = {"blob": b"not-json-secret-example"}
        with mock.patch.object(cred, "_api", return_value=api):
            with self.assertRaises(cred.CredentialError) as caught:
                cred.load_credentials()
        self.assertNotIn("secret-example", str(caught.exception))
        self.assertEqual(api.freed, 1)

    @unittest.skipUnless(os.environ.get("HUIJI_TEST_WINCRED") == "1", "set HUIJI_TEST_WINCRED=1 for isolated WinCred integration")
    def test_real_wincred_synthetic_isolated_target(self):
        # Never inspect or overwrite the user's normal target.
        target = "HuijiDesktop/OfflineTest/" + uuid.uuid4().hex
        with mock.patch.object(cred, "TARGET_NAME", target):
            try:
                self.assertIsNone(cred.load_credentials())
                cred.save_credentials("test-app", "test-key", "test-secret")
                self.assertTrue(cred.is_configured())
                item = cred.load_credentials()
                self.assertEqual(item.api_key, "test-key")
                cred.save_credentials("test-app2", "test-key2", "test-secret2")
                self.assertEqual(cred.load_credentials().app_id, "test-app2")
            finally:
                cred.delete_credentials()
            self.assertIsNone(cred.load_credentials())


if __name__ == "__main__":
    unittest.main()
