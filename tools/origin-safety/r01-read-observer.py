"""Linux host-only, read-only inotify counter for one synthetic fixture directory."""
import ctypes
import errno
import json
import os
import selectors
import struct
import sys

assert sys.platform.startswith('linux'), 'R01 observation requires real Linux inotify'
root, sentinel = sys.argv[1:3]
assert os.path.isdir(root) and '/' not in sentinel
libc = ctypes.CDLL(None, use_errno=True)
libc.inotify_init1.argtypes = [ctypes.c_int]
libc.inotify_add_watch.argtypes = [ctypes.c_int, ctypes.c_char_p, ctypes.c_uint32]
fd = libc.inotify_init1(os.O_NONBLOCK | os.O_CLOEXEC)
if fd < 0:
    raise OSError(ctypes.get_errno(), 'inotify_init1')
try:
    # CLOSE events separate consecutive reads; do not rely on coalesced OPEN events.
    mask = 0x20 | 0x10 | 0x08 | 0x80 | 0x01000000
    wd = libc.inotify_add_watch(fd, os.fsencode(root), mask)
    if wd < 0:
        raise OSError(ctypes.get_errno(), 'inotify_add_watch')
    opens = moved = 0
    counts = {}
    with selectors.DefaultSelector() as selector:
        selector.register(fd, selectors.EVENT_READ)
        print('READY', flush=True)
        while True:
            selector.select()
            try:
                data = os.read(fd, 65536)
            except OSError as error:
                if error.errno == errno.EAGAIN:
                    continue
                raise
            offset = 0
            while offset < len(data):
                assert offset + 16 <= len(data), 'partial inotify header'
                event_wd, event_mask, cookie, length = struct.unpack_from('iIII', data, offset)
                offset += 16
                assert offset + length <= len(data), 'partial inotify event'
                name = os.fsdecode(data[offset:offset + length].split(b'\0', 1)[0])
                offset += length
                assert not event_mask & 0x4000, 'inotify queue overflow: observation invalid'
                assert event_wd == wd and not event_mask & 0x8000, 'watch lost: observation invalid'
                if name.endswith('.json'):
                    if event_mask & 0x20:
                        opens += 1
                        counts[name] = counts.get(name, 0) + 1
                    if event_mask & 0x80:
                        moved += 1
                if name == sentinel and event_mask & 0x20:
                    # Inotify ordering drains all prior file events without a sleep.
                    print(json.dumps({'opens': opens, 'published': moved, 'files': counts}), flush=True)
finally:
    os.close(fd)
