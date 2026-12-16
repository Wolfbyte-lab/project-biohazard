/*
 * mf_sw.h - software (FFmpeg) ASF/WMV video + audio decode for the Media Foundation shim.
 *
 * Android ships no WMV3/VC-1 decoder at all, so the vendor MediaCodec path is the only
 * option the shim had and it produces zero frames on some devices. When FFmpeg is built
 * into the port (RE2_HAVE_FFMPEG), the shim hands video/x-ms-wmv movies to this decoder
 * instead of AMediaExtractor + AMediaCodec.
 */
#pragma once
#include <stddef.h>
#include <stdint.h>

#ifdef RE2_HAVE_FFMPEG

typedef struct mf_sw_video mf_sw_video;
typedef struct mf_sw_audio mf_sw_audio;

/* 1 when the software decoder is compiled in. */
int mf_sw_available(void);
/* e.g. "7.1.1" - for the diagnostic log line. */
const char *mf_sw_version(void);

/* Open the first video stream of an ASF file. NULL on any failure (caller falls back). */
mf_sw_video *mf_sw_video_open(int fd, uint64_t total_bytes);
uint32_t mf_sw_video_width(const mf_sw_video *v);
uint32_t mf_sw_video_height(const mf_sw_video *v);
uint32_t mf_sw_video_fps_num(const mf_sw_video *v);
uint32_t mf_sw_video_fps_den(const mf_sw_video *v);
uint64_t mf_sw_video_duration_100ns(const mf_sw_video *v);
unsigned mf_sw_video_frames(const mf_sw_video *v);

/* 1 = decoded frame (*out_data is a malloc'ed NV12 frame, caller owns it),
 * 0 = end of stream, -1 = decode error. */
int mf_sw_video_next(mf_sw_video *v, uint8_t **out_data, size_t *out_len, uint64_t *out_ts_100ns);
void mf_sw_video_seek_us(mf_sw_video *v, int64_t us);
void mf_sw_video_flush(mf_sw_video *v);
void mf_sw_video_close(mf_sw_video *v);

/* Open the first audio stream (WMA). NULL when the movie has none or it will not open. */
mf_sw_audio *mf_sw_audio_open(int fd, uint64_t total_bytes);
/* 1 = PCM (48 kHz, stereo, s16 interleaved; malloc'ed, caller owns it),
 * 0 = end of stream, -1 = decode error. */
int mf_sw_audio_next(mf_sw_audio *a, uint8_t **out_pcm, size_t *out_len, uint64_t *out_ts_100ns);
void mf_sw_audio_seek_us(mf_sw_audio *a, int64_t us);
void mf_sw_audio_flush(mf_sw_audio *a);
void mf_sw_audio_close(mf_sw_audio *a);

#endif /* RE2_HAVE_FFMPEG */
