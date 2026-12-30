"""Windows Credential Manager storage. No configuration file contains credentials.

Only the calling Windows user can normally access this generic credential. This
is protection at rest, not protection against programs running as that user.
"""
from __future__ import annotations

import ctypes
from ctypes import wintypes
from dataclasses import dataclass, field
import json
import os

TARGET_NAME = "HuijiDesktop/XfyunFileTranscription/v1"
_GENERIC = 1
_LOCAL_MACHINE = 2
_NOT_FOUND = 1168
_MAX_BLOB = 2560


class CredentialError(RuntimeError):
    """A safe message which never includes a credential or Windows buffer."""


@dataclass(frozen=True, repr=False)
class Credentials:
    app_id: str = field(repr=False)
    api_key: str = field(repr=False)
    api_secret: str = field(repr=False)

    def __post_init__(self):
        for name in ("app_id", "api_key", "api_secret"):
            value = getattr(self, name)
            if not isinstance(value, str) or not value.strip():
                raise CredentialError("请完整填写讯飞 AppID、APIKey、APISecret")
            value = value.strip()
            if len(value) > 512 or any(c.isspace() or ord(c) < 32 or ord(c) == 127 for c in value):
                raise CredentialError("讯飞凭据格式无效，请检查是否含空格或换行")
            object.__setattr__(self, name, value)

    def __repr__(self):
        return "Credentials(<redacted>)"


class _CREDENTIALW(ctypes.Structure):
    _fields_ = [
        ("Flags", wintypes.DWORD), ("Type", wintypes.DWORD),
        ("TargetName", wintypes.LPWSTR), ("Comment", wintypes.LPWSTR),
        ("LastWritten", wintypes.FILETIME), ("CredentialBlobSize", wintypes.DWORD),
        ("CredentialBlob", ctypes.POINTER(ctypes.c_ubyte)),
        ("Persist", wintypes.DWORD), ("AttributeCount", wintypes.DWORD),
        ("Attributes", ctypes.c_void_p), ("TargetAlias", wintypes.LPWSTR),
        ("UserName", wintypes.LPWSTR),
    ]


def _api():
    if os.name != "nt":
        raise CredentialError("凭据管理器需要在 Windows 上使用")
    dll = ctypes.WinDLL("Advapi32.dll", use_last_error=True)
    dll.CredWriteW.argtypes = [ctypes.POINTER(_CREDENTIALW), wintypes.DWORD]
    dll.CredWriteW.restype = wintypes.BOOL
    dll.CredReadW.argtypes = [wintypes.LPCWSTR, wintypes.DWORD, wintypes.DWORD,
                             ctypes.POINTER(ctypes.POINTER(_CREDENTIALW))]
    dll.CredReadW.restype = wintypes.BOOL
    dll.CredDeleteW.argtypes = [wintypes.LPCWSTR, wintypes.DWORD, wintypes.DWORD]
    dll.CredDeleteW.restype = wintypes.BOOL
    dll.CredFree.argtypes = [ctypes.c_void_p]
    dll.CredFree.restype = None
    return dll


def _failure(action: str):
    # Do not propagate a raw system exception whose arguments may include data.
    code = ctypes.get_last_error()
    raise CredentialError(f"Windows 凭据管理器{action}失败（系统错误 {code}）") from None


def save_credentials(app_id: str, api_key: str, api_secret: str) -> None:
    credentials = Credentials(app_id, api_key, api_secret)
    blob = json.dumps({"version": 1, "appId": credentials.app_id,
                       "apiKey": credentials.api_key, "apiSecret": credentials.api_secret},
                      ensure_ascii=False, separators=(",", ":")).encode("utf-8")
    if len(blob) > _MAX_BLOB:
        raise CredentialError("讯飞凭据内容过长")
    dll = _api()
    buffer = (ctypes.c_ubyte * len(blob)).from_buffer_copy(blob)
    credential = _CREDENTIALW()
    credential.Type = _GENERIC
    credential.TargetName = TARGET_NAME
    credential.Comment = "会记电脑整理工具：讯飞录音文件转写大模型"
    credential.CredentialBlobSize = len(blob)
    credential.CredentialBlob = ctypes.cast(buffer, ctypes.POINTER(ctypes.c_ubyte))
    credential.Persist = _LOCAL_MACHINE
    credential.UserName = "HuijiDesktop"
    try:
        if not dll.CredWriteW(ctypes.byref(credential), 0):
            _failure("保存")
    finally:
        ctypes.memset(buffer, 0, len(blob))


def load_credentials() -> Credentials | None:
    dll = _api()
    pointer = ctypes.POINTER(_CREDENTIALW)()
    if not dll.CredReadW(TARGET_NAME, _GENERIC, 0, ctypes.byref(pointer)):
        if ctypes.get_last_error() == _NOT_FOUND:
            return None
        _failure("读取")
    try:
        credential = pointer.contents
        if not 0 < credential.CredentialBlobSize <= _MAX_BLOB or not credential.CredentialBlob:
            raise CredentialError("已保存的讯飞凭据格式损坏，请重新填写")
        blob = ctypes.string_at(credential.CredentialBlob, credential.CredentialBlobSize)
        try:
            value = json.loads(blob.decode("utf-8"))
            if not isinstance(value, dict) or value.get("version") != 1:
                raise ValueError()
            return Credentials(value["appId"], value["apiKey"], value["apiSecret"])
        except (ValueError, KeyError, TypeError, UnicodeError):
            raise CredentialError("已保存的讯飞凭据格式损坏，请重新填写") from None
    finally:
        if pointer:
            credential = pointer.contents
            if credential.CredentialBlob and 0 < credential.CredentialBlobSize <= _MAX_BLOB:
                ctypes.memset(credential.CredentialBlob, 0, credential.CredentialBlobSize)
            dll.CredFree(pointer)


def is_configured() -> bool:
    """Presence check only; never exposes or deserializes a stored secret."""
    dll = _api()
    pointer = ctypes.POINTER(_CREDENTIALW)()
    if not dll.CredReadW(TARGET_NAME, _GENERIC, 0, ctypes.byref(pointer)):
        if ctypes.get_last_error() == _NOT_FOUND:
            return False
        _failure("检查")
    try:
        return 0 < pointer.contents.CredentialBlobSize <= _MAX_BLOB
    finally:
        credential = pointer.contents
        if credential.CredentialBlob and 0 < credential.CredentialBlobSize <= _MAX_BLOB:
            ctypes.memset(credential.CredentialBlob, 0, credential.CredentialBlobSize)
        dll.CredFree(pointer)


def delete_credentials() -> bool:
    dll = _api()
    if dll.CredDeleteW(TARGET_NAME, _GENERIC, 0):
        return True
    if ctypes.get_last_error() == _NOT_FOUND:
        return False
    _failure("删除")
