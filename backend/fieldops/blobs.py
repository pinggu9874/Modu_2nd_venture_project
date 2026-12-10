"""Private disk, immutable content-addressed objects and verified reads. Old inline rows stay readable."""
import hashlib,base64,os,re,tempfile
from pathlib import Path
from django.conf import settings

def root():
    value=getattr(settings,'SAFETY_MEDIA_ROOT',os.environ.get('SAFETY_MEDIA_ROOT'))
    if not value:return None
    p=Path(value)
    if not p.is_absolute() or not p.is_dir():raise OSError('private media volume unavailable')
    return p

def read_blob(key):
    if not re.fullmatch(r'[a-f0-9]{64}',key):raise OSError('invalid object digest')
    data=(root()/key[:2]/key).read_bytes()
    if hashlib.sha256(data).hexdigest()!=key:raise OSError('object integrity failure')
    return data

def publish_blob(temporary, target):
    if os.name != 'nt':
        os.link(temporary, target)
        return
    # Same directory and volume. Never replace an existing content-addressed object.
    import ctypes
    from ctypes import wintypes
    move = ctypes.WinDLL('kernel32', use_last_error=True).MoveFileExW
    move.argtypes = (wintypes.LPCWSTR, wintypes.LPCWSTR, wintypes.DWORD)
    move.restype = wintypes.BOOL
    if not move(str(temporary), str(target), 0x8):  # MOVEFILE_WRITE_THROUGH
        raise ctypes.WinError(ctypes.get_last_error())


def store_blob(data):
    key = hashlib.sha256(data).hexdigest()
    folder = root() / key[:2]
    folder.mkdir(mode=0o700, exist_ok=True)
    target = folder / key
    if not target.exists():
        tmp = tempfile.NamedTemporaryFile(dir=folder, delete=False)
        temporary = Path(tmp.name)
        try:
            with tmp as out:
                out.write(data)
                out.flush()
                os.fsync(out.fileno())
            try:
                publish_blob(temporary, target)
            except FileExistsError:
                pass  # A concurrent writer won. Verify its bytes below.
        finally:
            temporary.unlink(missing_ok=True)
    if os.name != 'nt':
        # A previous attempt might have published the name but failed its directory sync.
        for directory in (folder, folder.parent):
            fd = os.open(directory, os.O_RDONLY)
            try:
                os.fsync(fd)
            finally:
                os.close(fd)
    if read_blob(key) != data:
        raise OSError('object content mismatch')
    return key

def field_payload(payload):
    if 'pcm_pack_sha256' in payload:
        result = dict(payload)
        raw = read_blob(result.pop('pcm_pack_sha256'))
        offset, length = result.pop('pcm_offset'), result.pop('pcm_length')
        digest = result.pop('pcm_part_sha256')
        if not (0 <= offset < len(raw) and 0 < length <= len(raw) - offset):
            raise OSError('invalid PCM slice')
        chunk = raw[offset:offset + length]
        if hashlib.sha256(chunk).hexdigest() != digest:
            raise OSError('PCM slice integrity failure')
        result['pcm'] = base64.b64encode(chunk).decode()
        return result
    if 'pcm_object_sha256' not in payload:return payload
    result=dict(payload)
    result['pcm']=base64.b64encode(read_blob(result.pop('pcm_object_sha256'))).decode()
    return result

def media_raw(row):
    return bytes(row.packet) if row.packet else read_blob(row.digest)
