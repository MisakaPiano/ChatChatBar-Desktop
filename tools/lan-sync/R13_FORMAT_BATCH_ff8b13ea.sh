#!/usr/bin/env bash
# Draft control batch. No upload, clone, environment creation, emulator, install or packaging.
set -euo pipefail
sha=ff8b13eaf8abf6a50a3004496176aa0e3eb4e0bc
[[ ${GITHUB_ACTIONS:-} == true && ${RUNNER_OS:-} == Linux ]] || {
  echo 'Refusing local/DD1 execution; use the existing approved cloud entry.' >&2; exit 64;
}
descriptor="$(cd "$(dirname "$0")" && pwd)/R13_FORMAT_BATCH_ff8b13ea.json"
root=$(git rev-parse --show-toplevel)
[[ $(git -C "$root" rev-parse HEAD) == "$sha" ]] || { echo 'Wrong source SHA' >&2; exit 65; }
[[ -z $(git -C "$root" status --porcelain) ]] || { echo 'Source checkout is not clean' >&2; exit 65; }
out=$(mktemp -d "${RUNNER_TEMP:?}/r13-ff8b13ea.XXXXXX")
echo "Evidence directory: $out"
git -C "$root" show -s --format=fuller HEAD > "$out/source.txt"
cp -- "$descriptor" "$out/batch.json"
python3 - "$descriptor" "$root" <<'PY'
import json, subprocess, sys
d = json.load(open(sys.argv[1], encoding='utf-8-sig'))
for item in d['source_bindings']:
    actual = subprocess.check_output(['git', '-C', sys.argv[2], 'rev-parse', d['source_sha']+':'+item['path']], text=True).strip()
    assert actual == item['git_blob'], item['path']
PY
source_file="$root/app/sharedCore/src/main/kotlin/com/example/chatbar/data/local/JsonFileStorage.kt"
backup="$out/JsonFileStorage.original"
cp -- "$source_file" "$backup"
restore_source() { cp -- "$backup" "$source_file"; }
trap restore_source EXIT
cd "$root/app"
common=(-PlanSyncPreviewSeries=next -PlanSyncPreviewCode=87 '-Pkotlin.daemon.jvmargs=-Xmx4g'
        --no-daemon --max-workers=1 --no-parallel --console=plain --stacktrace)
run_phase() {
  local phase=$1 reports=$2 clean_task=$3 test_task=$4
  shift 4
  mkdir -p "$out/$phase"
  sha256sum "$source_file" > "$out/$phase/storage-sha256.txt"
  git -C "$root" diff --binary > "$out/$phase/source.diff"
  local rc=0
  local tasks=("$test_task")
  if [[ "$clean_task" != - ]]; then tasks=("$clean_task" "$test_task"); fi
  bash ./gradlew "${tasks[@]}" "$@" "${common[@]}" > "$out/$phase/console.log" 2>&1 || rc=$?
  python3 - "$descriptor" "$phase" "$reports" "$out/$phase" "$rc" <<'PY'
import json, pathlib, shutil, sys, xml.etree.ElementTree as ET
d = json.load(open(sys.argv[1], encoding='utf-8-sig'))
phase = d['phases'][sys.argv[2]]
destination = pathlib.Path(sys.argv[4])
cases = []
for p in sorted(pathlib.Path(sys.argv[3]).glob('TEST-*.xml')):
    shutil.copy2(p, destination / p.name)
    cases.extend(ET.parse(p).getroot().iter('testcase'))
def identity(c):
    name = c.get('name', '')
    if name.endswith('()'): name = name[:-2]
    return c.get('classname', '')+'#'+name
observed = [identity(c) for c in cases]
assert sorted(observed) == sorted(phase['expected_cases']), ('Missing/extra/duplicate cases', observed)
assert not any(c.find('skipped') is not None for c in cases), 'Unexpected skipped test'
failed = [c for c in cases if c.find('failure') is not None or c.find('error') is not None]
rc = int(sys.argv[5])
if phase['outcome'] == 'pass':
    assert rc == 0 and not failed, ('Positive phase failed', rc, [identity(c) for c in failed])
else:
    assert rc != 0 and len(failed) == len(cases), ('No-lock control did not fail exactly', rc)
    for c in failed:
        body = ET.tostring(c, encoding='unicode')
        assert 'TimeoutCancellationException' in body, ('Unexpected failure, not missing contention', identity(c))
result = {'phase':sys.argv[2], 'gradle_exit':rc, 'cases':observed,
          'failures_or_errors':len(failed), 'skipped':0, 'matched_expected_outcome':True}
(destination/'verified.json').write_text(json.dumps(result, indent=2), encoding='utf-8')
print(json.dumps(result))
PY
}
shared=com.example.chatbar.data.repository.FormatCardReferenceTransactionTest
home=com.example.chatbar.ui.home.HomeSessionCreationTest
first="$shared.aSettingsSaveArrivingAfterTheDeleteScanCannotReintroduceTheDeletedId"
second="$shared.deletionWaitsForAValidatedReferenceCommitThenRefusesTheInUseCard"
if [[ ${R13_REUSE_SHARED_TEN:-} == 48343031523:16304324601 ]]; then
  printf '%s\n' 'Shared10 reused only from verified ff8 run48343031523 artifact16304324601, SHA256 a0799edbf9ca406dc23473002268d6d264fbd28a45a3cd640a5268e53a264dc8' > "$out/shared10-reused.txt"
else
  run_phase shared_positive sharedCore/build/test-results/test :sharedCore:cleanTest :sharedCore:test --tests "$shared"
fi
# Resolve actual Android host-test tasks; AGP does not supply the assumed clean task.
bash ./gradlew :app:tasks --all "${common[@]}" > "$out/android-task-inventory.txt" 2>&1
home_task=$(python3 - "$out/android-task-inventory.txt" <<'PY'
import pathlib,re,sys
s=pathlib.Path(sys.argv[1]).read_text()
for task in ('testLanPreviewUnitTest','testDebugUnitTest'):
    if re.search(r'^'+task+r'(?:\s|$)',s,re.M):
        print(task); break
else: raise SystemExit('No supported Android host-test task was actually listed')
PY
)
printf '%s\n' "$home_task" > "$out/home-task.txt"
run_phase home_positive "app/build/test-results/$home_task" - ":app:$home_task" --tests "$home"
# Mutation is confined to this disposable cloud checkout and is never committed or published.
python3 - "$source_file" <<'PY'
import pathlib, sys
p = pathlib.Path(sys.argv[1]); original = p.read_bytes()
start = original.index(b'    internal suspend fun <T> withFormatCardReferences(')
end = original.index(b'\n    private fun mutexFor(', start)
replacement = b'    internal suspend fun <T> withFormatCardReferences(operation: suspend () -> T): T = withNormalOperation { operation() }\n'
p.write_bytes(original[:start] + replacement + original[end:])
PY
run_phase no_lock_control sharedCore/build/test-results/test :sharedCore:cleanTest :sharedCore:test --tests "$first" --tests "$second"
restore_source
cmp -- "$backup" "$source_file"
git -C "$root" diff --exit-code -- "$source_file"
run_phase restored_lock_control sharedCore/build/test-results/test :sharedCore:cleanTest :sharedCore:test --tests "$first" --tests "$second"
[[ -z $(git -C "$root" status --porcelain) ]] || { echo 'Source not restored cleanly' >&2; exit 65; }
printf '%s\n' 'Expected outcomes matched: original shared 10, home 3, no-lock 2 negative controls, restored 2 positive controls.'
