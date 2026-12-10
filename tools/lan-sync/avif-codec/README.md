# AVIF codec capability investigation

This isolated probe uses one pinned public AVIF and malformed synthetic variants.
It does not register an ImageIO provider, change application resource validation,
implement a production codec adapter, or alter sync/wire formats.

Inputs are defined by codec-lock.json. Obtain the official ZIP separately; the
probe verifies both archive and executable digests before extracting just
avifdec.exe into a **new** output directory. It never downloads or installs tools,
overwrites prior output, deletes files, or reads application data.

Run on Windows x64 with existing Python 3.9+ (standard library only):

```powershell
python tools/lan-sync/avif-codec/probe_official_codec.py --archive <official-zip> --output <new-private-evidence-directory>
```

The probe records 12 short process invocations, raw stdout/stderr and RESULT.json.
Its ten-second per-invocation timeout is a harness bound, not a production native
memory or CPU limit. A loader/OS crash cannot satisfy an expected negative result.
Pixel values are observations; this lossy vector provides no exact color oracle.
The two width/height negatives mutate the container declaration of the one-pixel
vector; they are not two independently encoded valid photographs.

Scope includes normal and misnamed bytes, PNG output dimensions and equality,
parser size/dimension refusal, malformed/missing input, and availability of CLI
switches. No application apply/display/request/export, transaction rollback,
reconstructed Workspace, Android acceptance, clean Windows package, upgrade or
LAN result follows from this probe.

The tools ZIP is not committed or redistributed. Before any production packaging,
the exact binary closure and all notices must be independently resolved. A source
license for libavif alone does not cover its static codecs, conversion libraries,
image writers or Microsoft runtime. No production dependency is selected here.
