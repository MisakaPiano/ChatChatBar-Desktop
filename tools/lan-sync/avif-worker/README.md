# Windows AVIF validation worker candidate

This batch only adds bounded AV1 color/alpha decoding to the ordinary Desktop
sync resource validator. Original bytes and hashes remain authoritative.
Display, request images, exports, sync wire formats and Android are unchanged.
It is not a deliverable package or the former full-consumer four-case suite.

The optional Gradle property `-PccbAvifWorkerBuild=true` builds resources on the
existing `windows-2022` Actions image (MSVC 2022 is checked before compilation).
No compiler is installed by this workflow. No native build runs by default or on DD1;
`build_worker.py` refuses outside that runner. Without bundled resources the
previous `SYNC_IMAGE_CODEC_UNAVAILABLE` refusal remains. No runtime downloads,
PATH lookup or configurable executable override is used by the validator.

Sources are pinned to libavif c5240fc79fe5c2407e10afd35f5505ef6333ea49 and
libaom 3.15.3 b141d9c45db236335351c8a4b2a14b3ade27c937. Only the AOM decoder is enabled;
encoding, apps, tests, libyuv, image writers and other codecs are disabled. The
recorded upstream build patch pins AOM 3.15.3 and disables its unused embedded libyuv.
MSVC static CRT is requested and the actual PE normal/delay imports must contain
only the explicitly permitted Windows OS imports before resources are copied.
Original dependency LICENSE/COPYING/NOTICE/PATENTS/AUTHORS files are gathered,
including AOM's patent license. NATIVE_BUILD.json binds the actual binary,
upstream commits, build patch, notices and project files. This does not replace
final package/signature/upgrade or legal distribution review.

The worker installs and verifies its own Windows Job limits before opening input:
one process, ten seconds user CPU, and `24 * pixelBudget + 64 MiB` process commit, rounded down to the actual
system page size before setting and strictly querying it (never increasing it).
Record pixel budget is at most the existing ordinary 32,000,000 pixels, width and
height at most 16,384, one frame, no incremental/progressive exposure, and color
plus alpha only. Exif/XMP are ignored before parse. Outer meta/moov payloads are
at most 4 MiB, file type payload 1024 bytes, top boxes 4096. Reads are EOF-clamped,
at most 64 MiB each, at most 262144 calls and `4 * fileSize + 64 MiB` cumulative.
No arbitrary limit is added to the whole sync package or original file length.
The original is opened without following a file reparse point, denies concurrent
write/delete access, and its identity/size/time are rechecked. Native stdout is
only a bounded fixed-format success line with actual decoded dimensions.

The host permits one active validator, fifteen seconds including admission,
128 bytes stdout and 1024 bytes stderr. It kills/waits for its own child on
deadline, thread interruption or output failure. Coroutine prefetch already uses
runInterruptible. Only read-only incoming dependency inspection and local planning capture carry the caller Job to image
validation checkpoints; all write/recovery gates explicitly clear this context
and retain their NonCancellable Job.
Cancellation at a validation checkpoint ends the child; it does not cancel the
authorized write phase.
Missing resources stay unsupported; malformed media, working budget and local
codec/IO failures remain distinct. Typed local codec failures escape dependency
content classification rather than blaming the authenticated source attachment.

Native memory enforcement is checked by a separate test executable requesting
128 MiB commit under a page-rounded-down `64 MiB + 24 B` Job request after
checking global headroom. Its bounded stderr records requested/applied/page values;
the builder and Desktop test require the actual limit to remain within budget. It is never
included in main resources. Desktop synthetic tests exercise actual Workspace
reception, PNG regression, invalid-input record/original preservation, budgets,
input IO, and the process owner's timeout/interruption/output limits. They do not
prove display/request/export, WAL crash recovery, cold reopen, packaging or LAN.

The first candidate a9a856e2 ran two shared tests successfully; native compilation
stopped at source-recipe byte identity before any Desktop test. Its raw evidence
is retained. The successor records checkout bytes/attributes and accepts only
verified CRLF/LF spelling of the exact pinned/controlled recipe. It adds actual
signed incoming Node/Dependencies/desktop-validator sharing-failure, malformed
content and retry checks. Incoming cancellation uses an owned controlled JVM child
after actual native validation, explicitly not cancellation mid native AV1 decode.
All successor Kotlin/C/build checks are pending until the dedicated batch runs.
Existing CLI probes are capability/reference evidence only and are not reused
as worker acceptance. `two-frame.avif` is a 1049-byte synthetic two-frame fixture
generated from a 70-byte Y4M by the pinned official tool; its reference proves
two decodable frames, not Android acceptance.
