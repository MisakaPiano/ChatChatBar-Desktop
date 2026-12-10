"""Probe-runner regressions only. Never launches the AVIF codec or builds an app."""
import argparse
import importlib.util
import io
import json
import os
from pathlib import Path
import subprocess
import sys
import time
import unittest

PROBE = Path(__file__).with_name('probe_official_codec.py')
spec = importlib.util.spec_from_file_location('avif_probe_under_test', PROBE)
probe = importlib.util.module_from_spec(spec)
spec.loader.exec_module(probe)
EVIDENCE = None


class ProbeHarnessTest(unittest.TestCase):
    def setUp(self):
        self.root = EVIDENCE / self._testMethodName
        self.root.mkdir()

    def rejected_cli(self, optimize_flag=None, optimize_env=None):
        output = self.root / 'must-not-exist'
        command = [sys.executable]
        if optimize_flag:
            command.append(optimize_flag)
        command += [str(PROBE), '--archive', str(self.root / 'missing.zip'), '--output', str(output)]
        env = dict(os.environ)
        env.pop('PYTHONOPTIMIZE', None)
        if optimize_env is not None:
            env['PYTHONOPTIMIZE'] = optimize_env
        process = subprocess.run(command, capture_output=True, timeout=10, env=env,
                                 creationflags=getattr(subprocess, 'CREATE_NO_WINDOW', 0))
        (self.root / 'stdout.log').write_bytes(process.stdout)
        (self.root / 'stderr.log').write_bytes(process.stderr)
        (self.root / 'child.json').write_text(json.dumps(dict(command=command, pythonOptimize=optimize_env, exit=process.returncode), indent=2), encoding='utf-8')
        self.assertEqual(1, process.returncode)
        self.assertIn(b'AVIF_PROBE_OPTIMIZATION_UNSUPPORTED', process.stderr)
        self.assertNotIn(b'FileNotFoundError', process.stderr)
        self.assertFalse(output.exists())

    def test_optimized_cli_refuses_before_input_or_native_launch(self):
        self.rejected_cli(optimize_flag='-O')

    def test_optimization_environment_refuses_before_input_or_native_launch(self):
        self.rejected_cli(optimize_env='2')

    def test_timeout_keeps_partial_logs_and_reaps_its_single_child(self):
        row = {}
        child = "import sys,time; print('OUT_READY',flush=True); print('ERR_READY',file=sys.stderr,flush=True); time.sleep(30)"
        with self.assertRaises(subprocess.TimeoutExpired) as caught:
            probe.capture_process([sys.executable, '-u', '-c', child], self.root, 'timeout', row, timeout=0.8)
        (self.root / 'row.json').write_text(json.dumps(row, indent=2), encoding='utf-8')
        self.assertTrue(row['timedOut'])
        self.assertTrue(row['childExited'])
        self.assertIsNotNone(row['exit'])
        self.assertLess(row['seconds'], 10)
        self.assertIn(b'OUT_READY', (self.root / 'timeout.stdout.log').read_bytes())
        self.assertIn(b'ERR_READY', (self.root / 'timeout.stderr.log').read_bytes())
        self.assertEqual(caught.exception.stdout, (self.root / 'timeout.stdout.log').read_bytes())
        self.assertEqual(caught.exception.stderr, (self.root / 'timeout.stderr.log').read_bytes())

    def test_normal_capture_records_mode_and_distinguishes_raw_lock_bytes(self):
        metadata = probe.startup_metadata()
        self.assertEqual(0, metadata['optimize'])
        self.assertTrue(metadata['debug'])
        self.assertEqual(sys.argv, metadata['argv'])
        self.assertEqual(sys.executable, metadata['executable'])
        lf, lf_hash = probe.lock_identity(b'{"x":1}\n')
        crlf, crlf_hash = probe.lock_identity(b'{"x":1}\r\n')
        self.assertEqual(lf, crlf)
        self.assertNotEqual(lf_hash['lockSha256'], crlf_hash['lockSha256'])
        self.assertEqual(lf_hash['lockLfSha256'], crlf_hash['lockLfSha256'])
        self.assertEqual(lf_hash['lockCanonicalJsonSha256'], crlf_hash['lockCanonicalJsonSha256'])
        row = {}
        child = "import sys; print('NORMAL_OUT',flush=True); print('NORMAL_ERR',file=sys.stderr,flush=True)"
        result = probe.capture_process([sys.executable, '-u', '-c', child], self.root, 'normal', row)
        (self.root / 'row.json').write_text(json.dumps(dict(startup=metadata, process=row), indent=2), encoding='utf-8')
        self.assertEqual(0, result.returncode)
        self.assertFalse(row['timedOut'])
        self.assertTrue(row['childExited'])
        self.assertIn(b'NORMAL_OUT', result.stdout)
        self.assertIn(b'NORMAL_ERR', result.stderr)


class RecordedResult(unittest.TextTestResult):
    def startTest(self, test):
        self.started = time.monotonic()
        super().startTest(test)

    def addSuccess(self, test):
        super().addSuccess(test)
        self.records.append(dict(case=test.id(), outcome='passed', seconds=round(time.monotonic()-self.started, 4)))

    def addFailure(self, test, err):
        super().addFailure(test, err)
        self.records.append(dict(case=test.id(), outcome='failure', traceback=self._exc_info_to_string(err, test)))

    def addError(self, test, err):
        super().addError(test, err)
        self.records.append(dict(case=test.id(), outcome='error', traceback=self._exc_info_to_string(err, test)))

    def addSkip(self, test, reason):
        super().addSkip(test, reason)
        self.records.append(dict(case=test.id(), outcome='skipped', reason=reason))

    def __init__(self, *args, **kwargs):
        super().__init__(*args, **kwargs)
        self.records = []


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--output', type=Path, required=True)
    args = parser.parse_args()
    EVIDENCE = args.output.absolute()
    EVIDENCE.mkdir(exist_ok=False)
    stream = io.StringIO()
    result = unittest.TextTestRunner(stream=stream, verbosity=2, resultclass=RecordedResult).run(unittest.defaultTestLoader.loadTestsFromTestCase(ProbeHarnessTest))
    (EVIDENCE / 'unittest.log').write_text(stream.getvalue(), encoding='utf-8')
    (EVIDENCE / 'RESULT.json').write_text(json.dumps(dict(tests=result.testsRun, failures=len(result.failures), errors=len(result.errors), skipped=len(result.skipped), startup=probe.startup_metadata(), cases=result.records, codecInvocations=0, projectBuilds=0), indent=2)+'\n', encoding='utf-8')
    print(stream.getvalue())
    raise SystemExit(0 if result.wasSuccessful() else 1)
