# Archive store

Holds the files. Later it runs on the owner's machine behind an
outbound-only tunnel; today it runs locally. Every route but `/health` needs
a grant from the api (`docs/architecture.md`, Grants). `/health` answers only
`{"status":"ok"}`, or 503 when the data dir is gone: no sizes, no activity.
`info` shows the numbers locally.

## Run

Every setting comes from env, the data dir included (never an argument):

```
./gradlew --no-daemon :store:bootJar
ARCHIVE_STORE_DATA_DIR=<ARCHIVE_STORE_DIR> java -jar store/build/libs/archive-store.jar init   # once
ARCHIVE_STORE_DATA_DIR=<ARCHIVE_STORE_DIR> java -jar store/build/libs/archive-store.jar        # serve
ARCHIVE_STORE_DATA_DIR=<ARCHIVE_STORE_DIR> java -jar store/build/libs/archive-store.jar info   # changes nothing
```

Env: `HOST` (127.0.0.1), `ARCHIVE_STORE_PORT` (4302), `ARCHIVE_STORE_DATA_DIR`
(`data/store` under the working dir), `ARCHIVE_GRANT_PUBLIC_KEY`,
`ARCHIVE_STORE_MAX_FILE_BYTES` (5 GiB), `ARCHIVE_STORE_QUOTA_BYTES` (250 GiB),
`ARCHIVE_WEB_ORIGINS`, `FFMPEG_PATH`.

A data dir must hold the `.archive-store` marker `init` writes. A missing data
dir is created at start only for the default `data/store` or a relative
`ARCHIVE_STORE_DATA_DIR` inside the working dir; for any absolute path the
store refuses to start (whatever the working dir, `/` included), so a disk
that isn't mounted never fills the system drive. `init`
refuses a folder that already has files (`lost+found` and the like aside).
While running, the store reads the marker again before each request (reusing
a good answer for 2 s, never before a 404): if the folder goes away or another
store's folder is in its place, `/health` and every route answer 503
`store_unavailable`, and nothing is written into the empty folder.

## Layout

```
<data dir>/
  .archive-store                 marker (format, createdAt)
  transcoder.json                a hash of the last start's ffmpeg -version
  blobs/<first 2 hex>/<blob id>/ original, display, poster, info.json
  uploads/<upload id>/           data (bytes so far; its size is the offset), upload.json
  tmp/                           work in progress; emptied at start
  trash/                         deleted blobs on their way out; emptied at start
```

Used bytes are counted from disk at every start (originals, copies, posters,
plus the declared size of each upload still arriving, or only what it wrote
once it has sent nothing for 15 minutes), so they survive restarts.
Interrupted completes are finished at start. A completed upload's
`upload.json` stays as long as its blob, so the api can always ask complete
again, and goes when the blob is deleted, or at start if the blob is gone.

Every file is flushed before it is renamed into place and every folder after
(`Syncs`), so `complete` and `DELETE` answer only once the change is on disk.
At start, a blob whose `info.json` is missing, empty or cut off is rebuilt by
sniffing its original again (its copies are made again); an `info.json` of
another format is left alone. A copy or poster whose size doesn't match
`info.json` is made again. Blob folders the store can't make sense of are left
alone and counted, never deleted.

`info.json` and `upload.json` have their own frozen shape
(`archive.store.disk.Records`, format 1, the same files the TypeScript store
wrote), mapped to `BlobInfo` on the way out.

## Types

A small sniffer (`archive.store.media.Sniffer`) decides from the bytes, never
the name or the declared type: PDF, JPEG, PNG, WebP, HEIC/HEIF (not AVIF), MP3
(after any ID3 tag), ADTS AAC, and MP4/MOV/M4A, whose tracks decide: H.264 or
HEVC video is a video, other video is refused, audio alone is `audio/mp4`. The
first look comes once 4100 bytes (or the whole file) have arrived; anything
else is refused then. Complete sniffs the whole file again. The type must fit
the declared one (`AcceptedMime.sniffedFitsDeclared`). A download keeps its
name when the extension fits the real type, and gets the real type's extension
added otherwise (`invoice.exe` served as an MP3 is `invoice.exe.mp3`).

Dates: EXIF `DateTimeOriginal`, else `DateTimeDigitized`, read as text by
metadata-extractor, so the store's time zone never moves the day; for video
`com.apple.quicktime.creationdate` as written, else mvhd's creation time as a
UTC day (the store's own box reader). The first 16 MiB of a JPEG go to
metadata-extractor (its segments are at most 64 KiB each and come before
the image data). For PNG (`eXIf`), WebP (`EXIF`, after the
image) and HEIC/HEIF (the `Exif` item, through `iinf` and `iloc`) the store
finds the block itself (`ExifBlocks`, `Heif`): every length the file claims
is checked against the bytes really there, and the block is at most 4 MiB,
before anything is read, so a tiny file can't make the store allocate much.

## Copies

One job at a time (`Derivatives`), all through ffmpeg, run with an argument
list, a time limit, an empty environment, `tmp/` as its folder, a forced
demuxer and only the file protocol.

- HEIC/HEIF: a full-size JPEG; its poster comes from that JPEG. Phones save
  photos as grids of tiles. ffmpeg 7.x (and, from its source, 8.0) reads a
  grid as separate tiles, writes the first and exits 0, so the store checks
  the JPEG against the photo's size (the grid's output size, else `ispe`;
  either way round, for rotation) and marks a smaller copy `failed`, never
  `ready`. ffmpeg's changelog adds tiled HEIF to its command line in 8.1;
  the store's start-up note says when its ffmpeg is older.
- Video: an MP4 with H.264 and AAC (or no) audio is served as it is. Anything
  else becomes an MP4 with faststart: other video is H.264 scaled to fit
  1920 px; H.264 is copied (a MOV is only remuxed); audio that isn't AAC
  becomes AAC.
- Audio: MP3, ADTS AAC and AAC in M4A/MP4 are served as they are; another
  codec in M4A/MP4 (ALAC) becomes AAC.
- Posters: 640 px JPEGs, for videos and photos.

ffmpeg comes from `FFMPEG_PATH` (and nothing else then) or `PATH`, and must
have the libx264, aac and mjpeg encoders, the h264, hevc and mjpeg decoders
and the `filter_units` bitstream filter. Without it copies stay
`no-transcoder` ("no playable copy yet") and the original is served; after
ffmpeg is installed, a restart queues them. Every copy is made with
`+bitexact` (and an H.264 one without its SEI), so no copy carries the
versions of ffmpeg or x264 on the machine that made it.
While a copy is made it holds the room it is expected to take (twice the
original for an H.264 re-encode, three times for a HEIC's JPEG, the
original's size and an eighth otherwise, 1 MiB for a poster), so uploads
can't take it, and it may write no more than that. ffmpeg's `-fs` stops a
video or audio copy soon after its hold (what it had under way and the index
still land past it). A picture (a HEIC's JPEG, a poster) is one frame, which
`-fs` can't stop part-way, so it is written whole and can pass its hold until
its size is checked. A playable copy that reaches its hold is thrown away and
made again at once, holding twice as much (`copyRoom` in `info.json`, so
later tries start there); a poster that does has failed. A copy that can't be
made for lack of room is `failed` and waits: it is tried again whenever room
is freed, and at every start. Other failures are tried again at the next
starts, three runs in all, and three more after a start
with another ffmpeg (another `-version`, kept as a hash in `transcoder.json`),
so upgrading ffmpeg and restarting retries them. Stopping the store mid-copy
leaves it `pending`. The reason (ffmpeg's last lines, which can name paths)
stays in `info.json` and the store's log, never on the wire.

## Tests

`store/src/test`. `TestStore` starts the real app over its own data dir with
test grants and the parts a test swaps (`FakeTranscoder`, a clock, free disk,
flushes); every exchange is held to `openapi/store.yaml`. `LeakHttpTest` runs
every error path with a data dir named with a random marker and checks no
answer carries it. Fixtures (`src/test/resources/fixtures`) are what
`testing/Media` builds (`FixturesTest`; `ARCHIVE_WRITE_FIXTURES=1` writes
them again; pin the binary ones in `scripts/binary-files.sha256`): the JPEG,
PNG and MP3 decode; the MP4, MOV and HEIC hold boxes only. `info-format-1.json`
is an `info.json` the TypeScript store wrote.

`FfmpegTest` uses a real ffmpeg and skips, saying why, without one (in CI,
which has one, it fails instead); to run it as CI does, copy `/ffmpeg` out of
the image `.github/workflows/ci.yml` pins and set `FFMPEG_PATH` to it. It
checks that `-fs` stops a copy soon after its hold and leaves at least the
hold, and that ffmpeg takes the largest hold the store passes. It builds
a tiled HEIC from two libx265 tiles (`Media.heicGrid`, `Media.hevcTile`) and
checks the copy is the whole photo or `failed`, never a `ready` tile; with
`ARCHIVE_TEST_HEIC` set to a photo it checks that photo the same way.
`ProcessesTest` runs shell scripts in ffmpeg's place for the empty
environment, the time limit and cancel.
