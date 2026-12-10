"""Windows CLI capability probe. Never installs, deletes, or changes product data.

This is not a production decoder adapter or an app acceptance suite. It uses only
the pinned public one-pixel vector and deliberately malformed synthetic variants.
"""
import argparse
import base64
import hashlib
import json
import os
from pathlib import Path
import struct
import subprocess
import sys
import time
import zipfile
import zlib

# Assertions below are part of this probe's validation contract. Refuse before
# argument handling, archive reads or native launch if the interpreter removes them.
if not __debug__ or sys.flags.optimize != 0:
    raise SystemExit('AVIF_PROBE_OPTIMIZATION_UNSUPPORTED: run Python without -O/-OO or PYTHONOPTIMIZE')


def sha(data):
    return hashlib.sha256(data).hexdigest()


def startup_metadata():
    return dict(executable=sys.executable, version=sys.version, argv=list(sys.argv),
                optimize=sys.flags.optimize, debug=__debug__, flags=repr(sys.flags),
                originalArgv=getattr(sys, 'orig_argv', None),
                pythonOptimize=os.environ.get('PYTHONOPTIMIZE'))


def lock_identity(raw):
    value = json.loads(raw.decode('utf-8-sig'))
    return value, dict(lockSha256=sha(raw),
                       lockLfSha256=sha(raw.replace(b'\r\n', b'\n')),
                       lockCanonicalJsonSha256=sha(json.dumps(value, sort_keys=True, separators=(',', ':'), ensure_ascii=False).encode('utf-8')))


def capture_process(command, output, name, row, timeout=10):
    # Own only this single child. This is not a production process-tree sandbox.
    if timeout <= 0:
        raise ValueError('timeout must be positive')
    start = time.monotonic()
    with subprocess.Popen(list(map(str, command)), stdout=subprocess.PIPE, stderr=subprocess.PIPE,
                          creationflags=getattr(subprocess, 'CREATE_NO_WINDOW', 0)) as child:
        row['pid'] = child.pid
        try:
            stdout, stderr = child.communicate(timeout=timeout)
        except subprocess.TimeoutExpired:
            child.kill()
            stdout, stderr = child.communicate()
            row.update(exit=child.returncode, timedOut=True, childExited=child.poll() is not None,
                       timeoutSeconds=timeout, seconds=round(time.monotonic() - start, 4),
                       stdout=stdout.decode('utf-8', 'replace'), stderr=stderr.decode('utf-8', 'replace'))
            (output / (name + '.stdout.log')).write_bytes(stdout)
            (output / (name + '.stderr.log')).write_bytes(stderr)
            raise subprocess.TimeoutExpired(list(map(str, command)), timeout, output=stdout, stderr=stderr) from None
        row.update(exit=child.returncode, timedOut=False, childExited=child.poll() is not None,
                   seconds=round(time.monotonic() - start, 4),
                   stdout=stdout.decode('utf-8', 'replace'), stderr=stderr.decode('utf-8', 'replace'))
        (output / (name + '.stdout.log')).write_bytes(stdout)
        (output / (name + '.stderr.log')).write_bytes(stderr)
        return subprocess.CompletedProcess(list(map(str, command)), child.returncode, stdout, stderr)


def one_pixel_png(path):
    assert path.stat().st_size <= 65536
    raw = path.read_bytes()
    assert raw[:8] == b'\x89PNG\r\n\x1a\n'
    pos, chunks, image_data = 8, [], bytearray()
    while pos < len(raw):
        length = struct.unpack_from('>I', raw, pos)[0]
        kind = raw[pos + 4:pos + 8]
        body = raw[pos + 8:pos + 8 + length]
        assert len(body) == length and pos + length + 12 <= len(raw)
        assert zlib.crc32(kind + body) == struct.unpack_from('>I', raw, pos + 8 + length)[0]
        chunks.append(kind.decode('ascii'))
        if kind == b'IHDR':
            width, height, depth, color, compression, filtering, interlace = struct.unpack('>IIBBBBB', body)
            assert (width, height, depth, compression, filtering, interlace) == (1, 1, 8, 0, 0, 0)
            assert color in (2, 6)
        if kind == b'IDAT':
            image_data.extend(body)
        pos += length + 12
        if kind == b'IEND':
            break
    assert pos == len(raw) and chunks[0] == 'IHDR' and chunks[-1] == 'IEND'
    decoder = zlib.decompressobj()
    pixels = decoder.decompress(image_data, 6)
    assert decoder.eof and not decoder.unused_data and not decoder.unconsumed_tail
    assert len(pixels) == (4 if color == 2 else 5) and pixels[0] in range(5)
    # For a single pixel on the first row all PNG filter predictors are zero.
    return dict(dimensions=[width, height], pixelRGB=list(pixels[1:4]), outputBytes=len(raw), outputSha256=sha(raw))


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--archive', type=Path, required=True)
    parser.add_argument('--output', type=Path, required=True)
    args = parser.parse_args()
    if sys.platform != 'win32':
        raise SystemExit('This pinned probe requires Windows x64; no substitute backend is run.')
    lock_path = Path(__file__).with_name('codec-lock.json')
    lock, lock_hashes = lock_identity(lock_path.read_bytes())
    archive = args.archive.read_bytes()
    assert sha(archive) == lock['archive']['sha256']
    with zipfile.ZipFile(args.archive) as z:
        assert z.testzip() is None
        binary = z.read('avifdec.exe')
    assert sha(binary) == lock['executable']['sha256']
    source = base64.b64decode(lock['fixture']['base64'], validate=True)
    assert sha(source) == lock['fixture']['sha256']
    output = args.output.absolute()
    output.parent.resolve(strict=True)
    output.mkdir(exist_ok=False)
    assert output.resolve(strict=True) == output
    exe = output / 'avifdec.exe'
    exe.write_bytes(binary)
    rows = []
    result = dict(scope='Official tiny CLI capability only; not production codec, sync, packaging, color accuracy or complete resource-budget acceptance.', completed=False, productionCandidate=False, startup=startup_metadata(), **lock_hashes, archiveSha256=sha(archive), exeSha256=sha(binary), fixtureSha256=sha(source), cases=rows)

    def run(name, argv, success, png=False):
        row = dict(name=name, args=list(map(str, argv)), expectedSuccess=success)
        rows.append(row)
        process = capture_process([str(exe), *map(str, argv)], output, name, row)
        assert (process.returncode == 0) == success, row
        assert process.returncode in (0, 1), 'A loader/OS crash is not an expected negative case'
        if name in ('pixel-limit', 'dimension-limit'):
            assert 'dimensions are too large [2x1]' in row['stdout'] and 'Image decoded:' not in row['stdout']
        elif name == 'unknown':
            assert 'BMFF parsing failed' in row['stderr']
        elif name == 'truncated':
            assert 'Truncated data' in row['stderr']
        elif name == 'missing':
            assert 'Cannot open file for read:' in row['stderr']
        elif name.startswith('no-'):
            assert 'unrecognized option ' + str(argv[0]) in row['stderr']
        if png:
            row.update(one_pixel_png(Path(argv[-1])))

    try:
        run('version', ['--version'], True)
        assert 'Version: 1.4.2 ' in rows[-1]['stdout'] and 'dav1d [dec]:1.5.3' in rows[-1]['stdout']
        run('help', ['--help'], True)
        flags = ['--jobs', '1', '--size-limit', '1', '--dimension-limit', '1', '--depth', '8', '--png-compress', '0', '--index', '0', '--ignore-icc', '--']
        for name in ('ordinary.avif', 'legacy.jpg'):
            src, target = output / name, output / (name + '.png')
            src.write_bytes(source)
            run('decode-' + name, flags + [src, target], True, png=True)
            assert src.read_bytes() == source
        assert (output / 'ordinary.avif.png').read_bytes() == (output / 'legacy.jpg.png').read_bytes()
        ispe = source.index(b'ispe')
        assert struct.unpack_from('>II', source, ispe + 8) == (1, 1)
        wide = bytearray(source)
        struct.pack_into('>II', wide, ispe + 8, 2, 1)
        src = output / 'declared-2x1.avif'
        src.write_bytes(wide)
        for name, extra in [('pixel-limit', ['--size-limit', '1', '--dimension-limit', '10']), ('dimension-limit', ['--size-limit', '10', '--dimension-limit', '1'])]:
            target = output / (name + '.png')
            run(name, ['--jobs', '1', *extra, '--', src, target], False)
            assert not target.exists() and src.read_bytes() == wide
        for name, raw in [('unknown', b'not an image'), ('truncated', source[:16])]:
            src, target = output / (name + '.avif'), output / (name + '.png')
            src.write_bytes(raw)
            run(name, flags + [src, target], False)
            assert not target.exists() and src.read_bytes() == raw
        missing, target = output / 'not-created.avif', output / 'missing.png'
        run('missing', flags + [missing, target], False)
        assert not missing.exists() and not target.exists()
        for name, flag in [('no-frame-limit-option', '--image-count-limit'), ('no-ignore-exif-option', '--ignore-exif'), ('no-ignore-xmp-option', '--ignore-xmp')]:
            run(name, [flag, '1'] if flag == '--image-count-limit' else [flag], False)
        assert len(rows) == 12
        assert sha(args.archive.read_bytes()) == lock['archive']['sha256']
        result['completed'] = True
    except Exception as failure:
        result['failure'] = dict(type=type(failure).__name__, message=str(failure))
        raise
    finally:
        (output / 'RESULT.json').write_text(json.dumps(result, ensure_ascii=False, indent=2) + '\n', encoding='utf-8')
    print(json.dumps(dict(completed=True, processInvocations=len(rows), productionCandidate=False, result=str(output / 'RESULT.json'))))


if __name__ == '__main__':
    main()
