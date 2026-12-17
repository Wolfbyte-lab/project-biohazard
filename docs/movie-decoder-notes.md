# Movie decoder notes (RE7 cutscenes, exp-base branch)

Written after the 16-17 December 2026 work. Read this before changing anything in the movie path.

## What the problem was

RE7's cutscenes are ASF/WMV (VC-1 video + WMA audio). Android ships no VC-1 decoder, and the
port's Media Foundation shim had no ASF path at all: it detected the container and threw the
bytes away ("ASF/WMV detected, skipping without buffering"), so the game skipped every movie.
That is why the shim reader only ever produced 16 black frames and an end of stream.

## What works

`runtime/src/mf_ffmpeg.c` + `runtime/src/mf_sw.h` decode the movie in software with a minimal
LGPL FFmpeg (ASF demuxer, vc1/wmv3, wmav1/wmav2/wmapro, built by `tools/build_ffmpeg.sh`
inside the build container). The reader opens it from `mf_vid_open_fd()` when the file starts
with the ASF header GUID, builds a real `mf_vid_t` carrying the decoder's width, height,
stride, fps and duration, attaches the WMA track, and delivers frames through the normal
sample path.

## What was tried and does not help

- A delivery-size layer (deliver at a fraction of the screen, ow/oh/scale, a screen-size
  accessor). It was built on a wrong guess about the media type and is not needed. The
  decoder as it stood on 14 December (commit 10f39f15, no size logic at all) plays correctly
  at the stream's own 1920x1080.
- Forcing FullScreenMode/WindowMode in the seeded re7_config.ini. His own setting already
  persists once set to windowed, and windowed fills the screen on his device. Do not force it.
- Touching the launcher (android/native/android_main.c) beyond the display-key carry-forward
  he explicitly approved.

## Traps that cost hours

- `mf_frame_buf_t` is `{refs, len, ext, data[]}`. Software-decoded frames keep their bytes in
  `ext`, so anything that reads `fb->data` directly gets the flexible array, not the pixels.
  `mf_buf_Lock_` did exactly that and crashed on the first movie frame; it must use
  `mf_fb_data(fb)`.
- Zeroed NV12 is not black: it is dark green. Limited-range black is Y=0x10 with chroma 0x80.
- Their reader discards ASF bytes before any decoder can see them; the call site has to keep
  them, and fall back to their skip when the decoder will not open.
- FFmpeg's ASF demuxer can leave a stream's type unknown, and then `av_find_best_stream`
  answers AVERROR_STREAM_NOT_FOUND (0xF8 'STRM') even though the track is in the file.
- `tools/build.sh` mints a throwaway signing key unless `RE2_KEYSTORE` is set, so every run
  produced an APK that would not install over the previous one. The workflow now restores one
  project key from the repository secrets `RE7_KEYSTORE_B64` and `RE7_KEYSTORE_PASSWORD`;
  certificate SHA-256
  `B2:51:CA:20:8A:18:4A:98:16:72:1B:9A:9C:90:50:19:4D:7F:7A:87:DE:60:57:B2:FC:B6:2E:93:2D:B7:62:52`.

## Log lines that tell you which path a movie took

    [mf-sw] video: opening <bytes> bytes, first bytes <hex>
    [mf-sw] video: software VC-1 decode ready 1920x1080 @ 60/1 fps dur=33.53s
    [mf-sw] reader <p> opened 1920x1080 stride=1920 fps=60/1 audio=...
    [mf-codec] reader <p> delivering first real video frame
    [mf-sw] video: <step> failed: <ffmpeg reason>
    [mf-codec] reader <p>: no decoder opened this ASF/WMV stream (N bytes)
