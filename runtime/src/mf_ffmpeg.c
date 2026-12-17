/*
 * mf_ffmpeg.c - software ASF/WMV video + WMA audio decode for the Media Foundation shim.
 *
 * Why this exists: Android itself ships no WMV3/VC-1 decoder, so video/x-ms-wmv movies
 * depend entirely on the vendor media stack. On some devices that decoder starts, reports
 * a valid output format and then produces zero frames, which leaves the game's movie
 * prebuffer gate shut. This file decodes the movie in software with FFmpeg (LGPL build:
 * ASF demuxer + VC-1/WMV3 video decoders + WMA audio decoders + swresample, no GPL
 * components) and hands NV12 frames / 48 kHz stereo s16 PCM back to re2_compat.c.
 *
 * Everything here is behind RE2_HAVE_FFMPEG; without it the file compiles to nothing and
 * the port keeps the vendor MediaCodec path.
 */
#include <errno.h>
#include <stdarg.h>
#include <stddef.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>

#ifdef RE2_HAVE_FFMPEG

#include <libavcodec/avcodec.h>
#include <libavformat/avformat.h>
#include <libavutil/avutil.h>
#include <libavutil/channel_layout.h>
#include <libavutil/error.h>
#include <libavutil/imgutils.h>
#include <libavutil/mem.h>
#include <libavutil/opt.h>
#include <libavutil/samplefmt.h>
#include <libswresample/swresample.h>

#include "mf_sw.h"

extern void w64_log(const char *fmt, ...);

#define SW_AUDIO_RATE 48000
#define SW_AUDIO_CHANNELS 2
#define SW_IO_BUF 65536

/* ------------------------------------------------------------------ */
/* Shared demux + decode plumbing                                      */
/* ------------------------------------------------------------------ */

typedef struct {
    int fd;
    uint64_t total;
    int64_t pos;             /* byte offset of the next read */
    AVFormatContext *fmt;
    AVIOContext *avio;
    uint8_t *iobuf;
    AVCodecContext *dec;
    AVPacket *pkt;
    int stream;              /* index of the stream we decode */
    int demux_eof;           /* av_read_frame reported EOF */
    int flush_sent;          /* NULL packet handed to the decoder */
    int have_pending;        /* c->pkt holds a packet the decoder would not take yet */
    int64_t start_us;        /* timestamp of the first decoded frame */
    int logged_format;
} sw_ctx;

static int sw_io_read(void *opaque, uint8_t *buf, int buf_size)
{
    sw_ctx *c = (sw_ctx *)opaque;
    if (c->pos >= (int64_t)c->total) return AVERROR_EOF;
    int64_t left = (int64_t)c->total - c->pos;
    if (buf_size > left) buf_size = (int)left;
    if (buf_size <= 0) return AVERROR_EOF;
    ssize_t n = pread(c->fd, buf, (size_t)buf_size, (off_t)c->pos);
    if (n < 0) return AVERROR(errno == 0 ? EIO : errno);
    if (n == 0) return AVERROR_EOF;
    c->pos += n;
    return (int)n;
}

static int64_t sw_io_seek(void *opaque, int64_t offset, int whence)
{
    sw_ctx *c = (sw_ctx *)opaque;
    if (whence & AVSEEK_SIZE) return (int64_t)c->total;
    whence &= ~AVSEEK_FORCE;
    int64_t np;
    switch (whence) {
    case SEEK_SET: np = offset; break;
    case SEEK_CUR: np = c->pos + offset; break;
    case SEEK_END: np = (int64_t)c->total + offset; break;
    default: return AVERROR(EINVAL);
    }
    if (np < 0) np = 0;
    if (np > (int64_t)c->total) np = (int64_t)c->total;
    c->pos = np;
    return np;
}

static void sw_ctx_close(sw_ctx *c)
{
    if (!c) return;
    if (c->dec) avcodec_free_context(&c->dec);
    if (c->pkt) av_packet_free(&c->pkt);
    if (c->fmt) avformat_close_input(&c->fmt);
    if (c->avio) {
        /* avformat_close_input frees fmt->pb only for non-custom IO; ours is custom. */
        av_freep(&c->avio->buffer);
        avio_context_free(&c->avio);
    }
    c->iobuf = NULL;
}

/* Every failure below names the step and FFmpeg's own reason, so one run of the game is
 * enough to tell which part refused the movie. */
static const char *sw_err(int e)
{
    static __thread char buf[128];
    if (av_strerror(e, buf, sizeof buf) < 0) snprintf(buf, sizeof buf, "error %d", e);
    return buf;
}

static int sw_ctx_open(sw_ctx *c, int fd, uint64_t total_bytes, enum AVMediaType type,
                       const char *tag, int thread_count)
{
    memset(c, 0, sizeof(*c));
    c->fd = fd;
    c->total = total_bytes;
    c->stream = -1;

    if (fd < 0 || total_bytes < 64) {
        w64_log("[mf-sw] %s: refusing to open (fd=%d, %llu bytes)", tag, fd, (unsigned long long)total_bytes);
        return -1;
    }
    {
        uint8_t magic[16] = { 0 };
        ssize_t got = pread(fd, magic, sizeof magic, 0);
        w64_log("[mf-sw] %s: opening %llu bytes, first bytes %02x%02x%02x%02x %02x%02x%02x%02x (%zd read)",
                tag, (unsigned long long)total_bytes, magic[0], magic[1], magic[2], magic[3],
                magic[4], magic[5], magic[6], magic[7], got);
    }

    c->iobuf = (uint8_t *)av_malloc(SW_IO_BUF);
    if (!c->iobuf) { w64_log("[mf-sw] %s: out of memory for the read buffer", tag); return -1; }
    c->avio = avio_alloc_context(c->iobuf, SW_IO_BUF, 0, c, sw_io_read, NULL, sw_io_seek);
    if (!c->avio) { w64_log("[mf-sw] %s: avio_alloc_context failed", tag); av_freep(&c->iobuf); return -1; }

    c->fmt = avformat_alloc_context();
    if (!c->fmt) { w64_log("[mf-sw] %s: avformat_alloc_context failed", tag); sw_ctx_close(c); return -1; }
    c->fmt->pb = c->avio;
    c->fmt->flags |= AVFMT_FLAG_CUSTOM_IO;
    c->fmt->iformat = av_find_input_format("asf"); /* we only ever see ASF/WMV here */
    if (!c->fmt->iformat) {
        w64_log("[mf-sw] %s: FFmpeg has no ASF demuxer in this build", tag);
        sw_ctx_close(c);
        return -1;
    }
    {
    int oret = avformat_open_input(&c->fmt, NULL, c->fmt->iformat, NULL);
    if (oret < 0) {
        w64_log("[mf-sw] %s: avformat_open_input failed: %s", tag, sw_err(oret));
        c->fmt = NULL; /* avformat_open_input frees it on failure */
        sw_ctx_close(c);
        return -1;
    }
    }
    if (avformat_find_stream_info(c->fmt, NULL) < 0)
        w64_log("[mf-sw] %s: avformat_find_stream_info failed, using the header as-is", tag);

    const AVCodec *codec = NULL;
    int idx = av_find_best_stream(c->fmt, type, -1, -1, &codec, 0);
    if (idx < 0 && type == AVMEDIA_TYPE_AUDIO) {
        /* The ASF demuxer can leave a stream's type unknown, and then
         * av_find_best_stream answers "stream not found" even though the container
         * holds the track. List what the file really has and take the first stream
         * that a decoder in this build can open. */
        w64_log("[mf-sw] %s: av_find_best_stream found no audio (%d), container holds %u streams",
                tag, idx, c->fmt->nb_streams);
        for (unsigned i = 0; i < c->fmt->nb_streams; i++) {
            AVCodecParameters *par = c->fmt->streams[i]->codecpar;
            const AVCodec *d = avcodec_find_decoder(par->codec_id);
            w64_log("[mf-sw] %s: stream %u type=%d codec_id=%d (%s) decoder=%s channels=%d rate=%d",
                    tag, i, (int)par->codec_type, (int)par->codec_id,
                    avcodec_get_name(par->codec_id), d ? d->name : "none",
                    par->ch_layout.nb_channels, par->sample_rate);
            if (idx < 0 && d && d->type == AVMEDIA_TYPE_AUDIO) {
                idx = (int)i;
                codec = d;
                w64_log("[mf-sw] %s: using stream %u (%s) even though its type was unknown",
                        tag, i, d->name);
            }
        }
    }
    if (idx < 0 || !codec) {
        w64_log("[mf-sw] %s: no usable %s stream (av_find_best_stream=%d)",
                tag, type == AVMEDIA_TYPE_VIDEO ? "video" : "audio", idx);
        sw_ctx_close(c);
        return -1;
    }
    AVStream *st = c->fmt->streams[idx];
    c->dec = avcodec_alloc_context3(codec);
    if (!c->dec) { w64_log("[mf-sw] %s: avcodec_alloc_context3 failed", tag); sw_ctx_close(c); return -1; }
    {
        int pret = avcodec_parameters_to_context(c->dec, st->codecpar);
        if (pret < 0) {
            w64_log("[mf-sw] %s: avcodec_parameters_to_context(%s) failed: %s",
                    tag, codec->name, sw_err(pret));
            sw_ctx_close(c);
            return -1;
        }
    }
    c->dec->pkt_timebase = st->time_base;
    /* Phones have to fit a 1080p60 stream into a frame budget, and this software path is
     * the only decoder these movies have. FAST drops the checks that do not change the
     * picture on valid streams. */
    c->dec->flags2 |= AV_CODEC_FLAG2_FAST;
    if (type == AVMEDIA_TYPE_VIDEO) {
        /* VC-1's in-loop filter is a large slice of the decode cost, and the movie is
         * drawn at the launcher's resolution, well below the stream size. */
        c->dec->skip_loop_filter = AVDISCARD_ALL;
        /* B frames are never references in VC-1, so dropping them cannot corrupt the
         * picture and it halves the work on a 60 fps stream. HP_SW_KEEP_ALL_FRAMES=1
         * keeps every frame when the user wants maximum smoothness. */
        const char *keep = getenv("HP_SW_KEEP_ALL_FRAMES");
        if (!(keep && *keep && atoi(keep) != 0))
            c->dec->skip_frame = AVDISCARD_NONREF;
    }
    if (thread_count > 1) {
        c->dec->thread_count = thread_count;
        c->dec->thread_type = FF_THREAD_FRAME;
    }
    {
    int cret = avcodec_open2(c->dec, codec, NULL);
    if (cret < 0) {
        w64_log("[mf-sw] %s: avcodec_open2(%s) failed: %s", tag, codec->name, sw_err(cret));
        sw_ctx_close(c);
        return -1;
    }
    }
    c->pkt = av_packet_alloc();
    if (!c->pkt) { w64_log("[mf-sw] %s: av_packet_alloc failed", tag); sw_ctx_close(c); return -1; }
    c->stream = idx;
    c->start_us = AV_NOPTS_VALUE;
    if (!c->logged_format) {
        c->logged_format = 1;
        w64_log("[mf-sw] %s: FFmpeg %s %s stream %d codec=%s %dx%d", tag, av_version_info(),
                type == AVMEDIA_TYPE_VIDEO ? "video" : "audio", idx, codec->name,
                c->dec->width, c->dec->height);
    }
    return 0;
}

/* Feed one packet to the decoder. Returns 1 when a packet was sent, 0 at end of input,
 * -1 on a demux error worth reporting. */
static int sw_ctx_send_packet(sw_ctx *c)
{
    if (c->flush_sent) return 0;
    if (c->demux_eof) {
        avcodec_send_packet(c->dec, NULL); /* flush */
        c->flush_sent = 1;
        return 0;
    }
    if (c->have_pending) {
        int r = avcodec_send_packet(c->dec, c->pkt);
        if (r == AVERROR(EAGAIN)) return 1; /* still full, keep it for the next call */
        av_packet_unref(c->pkt);
        c->have_pending = 0;
        if (r < 0 && r != AVERROR_EOF) return -1;
        return 1;
    }
    for (;;) {
        int r = av_read_frame(c->fmt, c->pkt);
        if (r < 0) {
            c->demux_eof = 1;
            avcodec_send_packet(c->dec, NULL);
            c->flush_sent = 1;
            return 0;
        }
        if (c->pkt->stream_index != c->stream) {
            av_packet_unref(c->pkt);
            continue;
        }
        r = avcodec_send_packet(c->dec, c->pkt);
        if (r == AVERROR(EAGAIN)) {
            /* Decoder is full: hold on to the packet and retry after draining. */
            c->have_pending = 1;
            return 1;
        }
        av_packet_unref(c->pkt);
        if (r < 0 && r != AVERROR_EOF) return -1;
        return 1;
    }
}

static uint64_t sw_ctx_ts_100ns(sw_ctx *c, int64_t pts)
{
    if (pts == AV_NOPTS_VALUE) return 0;
    AVStream *st = c->fmt->streams[c->stream];
    int64_t us = av_rescale_q(pts, st->time_base, (AVRational){1, 1000000});
    if (c->start_us == AV_NOPTS_VALUE) c->start_us = us;
    if (us < c->start_us) us = c->start_us;
    return (uint64_t)(us - c->start_us) * 10ull;
}

static void sw_ctx_seek_us(sw_ctx *c, int64_t us)
{
    if (!c->fmt || c->stream < 0) return;
    AVStream *st = c->fmt->streams[c->stream];
    int64_t ts = av_rescale_q(us, (AVRational){1, 1000000}, st->time_base);
    if (av_seek_frame(c->fmt, c->stream, ts, AVSEEK_FLAG_BACKWARD) < 0) {
        /* Retry from the start of the file before giving up. */
        c->pos = 0;
        av_seek_frame(c->fmt, c->stream, 0, AVSEEK_FLAG_BACKWARD);
    }
    if (c->dec) avcodec_flush_buffers(c->dec);
    av_packet_unref(c->pkt);
    c->demux_eof = 0;
    c->flush_sent = 0;
    c->have_pending = 0;
    c->start_us = AV_NOPTS_VALUE;
}

static void sw_ctx_flush(sw_ctx *c)
{
    if (!c->fmt || c->stream < 0) return;
    if (c->dec) avcodec_flush_buffers(c->dec);
    av_packet_unref(c->pkt);
    c->demux_eof = 0;
    c->flush_sent = 0;
    c->have_pending = 0;
    c->start_us = AV_NOPTS_VALUE;
}

/* The launcher's render size, from runtime/src/user32.c: the movie is drawn at that size. */

/* ------------------------------------------------------------------ */
/* Video                                                               */
/* ------------------------------------------------------------------ */

struct mf_sw_video {
    sw_ctx c;
    AVFrame *frame;
    uint32_t w, h;          /* decoded size (the stream's own) */
    uint32_t ow, oh;        /* delivered size: what the game allocates and copies */
    uint32_t scale;         /* whole downscale factor from w,h to ow,oh */
    uint32_t fps_num, fps_den;
    uint64_t duration_100ns;
    unsigned frames;
    int bad_format_logged;
    int err_logged;
    unsigned seq;            /* frames handed out, for the timestamp fallback */
};

int mf_sw_available(void) { return 1; }
const char *mf_sw_version(void) { return av_version_info(); }

mf_sw_video *mf_sw_video_open(int fd, uint64_t total_bytes)
{
    mf_sw_video *v = (mf_sw_video *)calloc(1, sizeof(*v));
    if (!v) { w64_log("[mf-sw] video: out of memory for the decoder state"); return NULL; }
    /* FFmpeg's VC-1 decoder declares no threading capability at all (libavcodec/vc1dec.c:
     * AV_CODEC_CAP_DR1 | AV_CODEC_CAP_DELAY only), so the decoder clamps this back to one
     * thread however many we ask for. The cost has to come out of the frame around the
     * decode instead, which is what the delivered size below does. */
    long ncpu = sysconf(_SC_NPROCESSORS_ONLN);
    int vthreads = ncpu >= 4 ? 4 : (ncpu >= 2 ? (int)ncpu : 2);
    if (sw_ctx_open(&v->c, fd, total_bytes, AVMEDIA_TYPE_VIDEO, "video", vthreads) < 0) {
        free(v);
        return NULL;
    }
    v->frame = av_frame_alloc();
    if (!v->frame) {
        w64_log("[mf-sw] video: av_frame_alloc failed");
        sw_ctx_close(&v->c);
        free(v);
        return NULL;
    }

    AVStream *st = v->c.fmt->streams[v->c.stream];
    v->w = (uint32_t)(v->c.dec->width > 0 ? v->c.dec->width : st->codecpar->width);
    v->h = (uint32_t)(v->c.dec->height > 0 ? v->c.dec->height : st->codecpar->height);
    if (v->w == 0 || v->h == 0 || v->w > 4096 || v->h > 4096) {
        w64_log("[mf-sw] video: bad dimensions %ux%u", v->w, v->h);
        mf_sw_video_close(v);
        return NULL;
    }
    /* The movie is drawn through the launcher's render size, well under the stream's own
     * 1920x1080, so hand the game frames at the size it actually draws: the VC-1 decode is
     * unchanged, but the YUV->NV12 conversion, the copy the game makes through COM and the
     * texture upload all cost a quarter at half the size. Whole factors only, so the aspect
     * ratio is exact and nothing is distorted. */
    {
        /* Deliver at the stream's own size until the reader's media type is wired to a smaller
         * one: their sample consumer sizes the texture from the media type, so a downscaled frame
         * against a full-size type shows a quarter of the picture. Correct image first. */
        uint32_t want_h = v->h;
        v->scale = 1u;
        while (v->scale < 4u && (v->h / (v->scale * 2u)) >= want_h) v->scale *= 2u;
    }
    v->ow = (v->w / v->scale) & ~1u;
    v->oh = (v->h / v->scale) & ~1u;

    AVRational fr = av_guess_frame_rate(v->c.fmt, st, NULL);
    if (fr.num > 0 && fr.den > 0 && fr.num <= 240 * fr.den) {
        v->fps_num = (uint32_t)fr.num;
        v->fps_den = (uint32_t)fr.den;
    } else {
        v->fps_num = 30000u;
        v->fps_den = 1001u;
    }
    int64_t dur = st->duration > 0 ? st->duration : v->c.fmt->duration;
    if (st->duration > 0) dur = av_rescale_q(st->duration, st->time_base, (AVRational){1, 1000000});
    else dur = v->c.fmt->duration;
    if (dur > 0) v->duration_100ns = (uint64_t)dur * 10ull;
    w64_log("[mf-sw] video: software VC-1 decode ready %ux%u @ %u/%u fps dur=%.2fs, delivering %ux%u (1/%u)",
            v->w, v->h, v->fps_num, v->fps_den, (double)dur / 1e6, v->ow, v->oh, v->scale);
    w64_log("[mf-sw] video: decode threads=%d (ffmpeg vc1 decoder has no threading), fast=1 loopfilter=skip nonref=%s",
            v->c.dec->thread_count, v->c.dec->skip_frame == AVDISCARD_NONREF ? "skip" : "keep");
    return v;
}

uint32_t mf_sw_video_width(const mf_sw_video *v) { return v ? v->ow : 0; }
uint32_t mf_sw_video_height(const mf_sw_video *v) { return v ? v->oh : 0; }
uint32_t mf_sw_video_fps_num(const mf_sw_video *v) { return v ? v->fps_num : 0; }
uint32_t mf_sw_video_fps_den(const mf_sw_video *v) { return v ? v->fps_den : 0; }
uint64_t mf_sw_video_duration_100ns(const mf_sw_video *v) { return v ? v->duration_100ns : 0; }
unsigned mf_sw_video_frames(const mf_sw_video *v) { return v ? v->frames : 0; }

/* YUV420P -> NV12 (Y plane, then interleaved U/V) at the delivered size: cropped to the frame's
 * visible size and downscaled by v->scale. At scale 2 the luma is a 2x2 box average and the chroma
 * averages the matching 4x4 luma area, which is what a 4:2:0 downsample by two is; the picture is
 * drawn at that size anyway, so nothing is lost that the display would have shown. */
static uint8_t *sw_frame_to_nv12(mf_sw_video *v, const AVFrame *f, size_t *out_len)
{
    uint32_t sw = v->w, sh = v->h;
    if ((uint32_t)f->width < sw) sw = (uint32_t)f->width;
    if ((uint32_t)f->height < sh) sh = (uint32_t)f->height;
    uint32_t scale = v->scale ? v->scale : 1u;
    uint32_t w = (sw / scale) & ~1u;
    uint32_t h = (sh / scale) & ~1u;
    if (w == 0 || h == 0) return NULL;

    size_t len = (size_t)w * h * 3u / 2u;
    uint8_t *buf = (uint8_t *)malloc(len);
    if (!buf) return NULL;
    uint8_t *dy = buf;
    uint8_t *duv = buf + (size_t)w * h;
    const uint8_t *sy = f->data[0], *su = f->data[1], *sv = f->data[2];
    const size_t sly = (size_t)f->linesize[0], slu = (size_t)f->linesize[1], slv = (size_t)f->linesize[2];

    if (scale == 1u) {
        for (uint32_t y = 0; y < h; y++)
            memcpy(dy + (size_t)y * w, sy + (size_t)y * sly, w);

        for (uint32_t y = 0; y < h / 2u; y++) {
            uint8_t *d = duv + (size_t)y * w;
            const uint8_t *u = su + (size_t)y * slu;
            const uint8_t *vv = sv + (size_t)y * slv;
            /* Two chroma pairs per store: the per-byte version cost about a million scattered
             * writes per 1080p frame, which at 60 fps is real time on a phone. */
            uint32_t x = 0;
            for (; x + 2u <= w / 2u; x += 2u) {
                uint32_t p = (uint32_t)u[x] | ((uint32_t)vv[x] << 8)
                           | ((uint32_t)u[x + 1u] << 16) | ((uint32_t)vv[x + 1u] << 24);
                memcpy(d + (size_t)x * 2u, &p, sizeof p);
            }
            for (; x < w / 2u; x++) {
                d[x * 2u] = u[x];
                d[x * 2u + 1u] = vv[x];
            }
        }
    } else {
        for (uint32_t y = 0; y < h; y++) {
            const uint8_t *r0 = sy + (size_t)(y * scale) * sly;
            uint8_t *d = dy + (size_t)y * w;
            if (scale == 2u) {
                const uint8_t *r1 = r0 + sly;
                for (uint32_t x = 0; x < w; x++)
                    d[x] = (uint8_t)(((uint32_t)r0[x * 2u] + r0[x * 2u + 1u]
                                    + r1[x * 2u] + r1[x * 2u + 1u] + 2u) >> 2);
            } else {
                for (uint32_t x = 0; x < w; x++) d[x] = r0[x * scale];
            }
        }

        for (uint32_t y = 0; y < h / 2u; y++) {
            uint8_t *d = duv + (size_t)y * w;
            const uint8_t *u0 = su + (size_t)(y * scale) * slu;
            const uint8_t *v0 = sv + (size_t)(y * scale) * slv;
            if (scale == 2u) {
                const uint8_t *u1 = u0 + slu, *v1 = v0 + slv;
                for (uint32_t x = 0; x < w / 2u; x++) {
                    uint32_t uu = ((uint32_t)u0[x * 2u] + u0[x * 2u + 1u]
                                 + u1[x * 2u] + u1[x * 2u + 1u] + 2u) >> 2;
                    uint32_t vv = ((uint32_t)v0[x * 2u] + v0[x * 2u + 1u]
                                 + v1[x * 2u] + v1[x * 2u + 1u] + 2u) >> 2;
                    d[x * 2u] = (uint8_t)uu;
                    d[x * 2u + 1u] = (uint8_t)vv;
                }
            } else {
                for (uint32_t x = 0; x < w / 2u; x++) {
                    d[x * 2u] = u0[x * scale];
                    d[x * 2u + 1u] = v0[x * scale];
                }
            }
        }
    }
    *out_len = len;
    return buf;
}

int mf_sw_video_next(mf_sw_video *v, uint8_t **out_data, size_t *out_len, uint64_t *out_ts_100ns)
{
    if (!v) return -1;
    if (out_data) *out_data = NULL;
    if (out_len) *out_len = 0;
    if (out_ts_100ns) *out_ts_100ns = 0;

    for (int guard = 0; guard < 512; guard++) {
        int r = avcodec_receive_frame(v->c.dec, v->frame);
        if (r == 0) {
            if (v->frame->format != AV_PIX_FMT_YUV420P && v->frame->format != AV_PIX_FMT_YUVJ420P) {
                if (!v->bad_format_logged) {
                    v->bad_format_logged = 1;
                    w64_log("[mf-sw] video: unsupported pixel format %s, need yuv420p",
                            av_get_pix_fmt_name((enum AVPixelFormat)v->frame->format));
                }
                av_frame_unref(v->frame);
                return -1;
            }
            size_t len = 0;
            uint8_t *nv12 = sw_frame_to_nv12(v, v->frame, &len);
            int64_t pts = v->frame->best_effort_timestamp;
            if (pts == AV_NOPTS_VALUE) pts = v->frame->pts;
            uint64_t ts = sw_ctx_ts_100ns(&v->c, pts);
            av_frame_unref(v->frame);
            if (!nv12) return -1;
            if (ts == 0 && v->seq > 0) {
                /* Some ASF files carry no per-frame timestamps: synthesise from fps. */
                ts = (uint64_t)v->seq * 10000000ull * v->fps_den / (v->fps_num ? v->fps_num : 1u);
            }
            v->seq++;
            v->frames++;
            if (out_data) *out_data = nv12; else free(nv12);
            if (out_len) *out_len = len;
            if (out_ts_100ns) *out_ts_100ns = ts;
            return 1;
        }
        if (r == AVERROR_EOF) return 0;
        if (r != AVERROR(EAGAIN)) {
            if (!v->err_logged) {
                char e[64];
                av_strerror(r, e, sizeof e);
                v->err_logged = 1;
                w64_log("[mf-sw] video: receive_frame error %d (%s) after %u frames",
                        r, e, v->frames);
            }
            return -1;
        }
        int s = sw_ctx_send_packet(&v->c);
        if (s < 0 && !v->err_logged) {
            v->err_logged = 1;
            w64_log("[mf-sw] video: demuxer/decoder rejected a packet after %u frames", v->frames);
        }
        if (s == 0 && v->c.flush_sent) continue; /* drain the decoder, then EOF */
    }
    return -1;
}

void mf_sw_video_seek_us(mf_sw_video *v, int64_t us)
{
    if (!v) return;
    sw_ctx_seek_us(&v->c, us);
    av_frame_unref(v->frame);
    v->seq = (unsigned)(us > 0 ? (uint64_t)us * v->fps_num / (1000000ull * (v->fps_den ? v->fps_den : 1u)) : 0);
}

void mf_sw_video_flush(mf_sw_video *v)
{
    if (!v) return;
    sw_ctx_flush(&v->c);
    av_frame_unref(v->frame);
}

void mf_sw_video_close(mf_sw_video *v)
{
    if (!v) return;
    if (v->frame) av_frame_free(&v->frame);
    sw_ctx_close(&v->c);
    free(v);
}

/* ------------------------------------------------------------------ */
/* Audio                                                               */
/* ------------------------------------------------------------------ */

struct mf_sw_audio {
    sw_ctx c;
    AVFrame *frame;
    SwrContext *swr;
    uint8_t *out;
    size_t out_cap;
    unsigned frames;
    int err_logged;
};

mf_sw_audio *mf_sw_audio_open(int fd, uint64_t total_bytes)
{
    mf_sw_audio *a = (mf_sw_audio *)calloc(1, sizeof(*a));
    if (!a) return NULL;
    if (sw_ctx_open(&a->c, fd, total_bytes, AVMEDIA_TYPE_AUDIO, "audio", 1) < 0) {
        free(a);
        return NULL;
    }
    a->frame = av_frame_alloc();
    if (!a->frame) { sw_ctx_close(&a->c); free(a); return NULL; }
    w64_log("[mf-sw] audio: software WMA decode ready (-> %d Hz, %d ch, s16)", SW_AUDIO_RATE,
            SW_AUDIO_CHANNELS);
    return a;
}

/* Convert one decoded audio frame to 48 kHz stereo s16 interleaved. */
static int sw_audio_convert(mf_sw_audio *a, uint8_t **out_pcm, size_t *out_len)
{
    AVFrame *f = a->frame;
    if (f->ch_layout.nb_channels <= 0) {
        av_channel_layout_default(&f->ch_layout, SW_AUDIO_CHANNELS);
    }
    if (!a->swr) {
        AVChannelLayout out_ch;
        av_channel_layout_default(&out_ch, SW_AUDIO_CHANNELS);
        int r = swr_alloc_set_opts2(&a->swr, &out_ch, AV_SAMPLE_FMT_S16, SW_AUDIO_RATE,
                                    &f->ch_layout, (enum AVSampleFormat)f->format,
                                    f->sample_rate, 0, NULL);
        if (r < 0 || !a->swr) {
            w64_log("[mf-sw] audio: cannot resample %s %d Hz -> %d Hz s16",
                    av_get_sample_fmt_name((enum AVSampleFormat)f->format), f->sample_rate,
                    SW_AUDIO_RATE);
            return -1;
        }
        if (swr_init(a->swr) < 0) {
            w64_log("[mf-sw] audio: swr_init failed");
            swr_free(&a->swr);
            return -1;
        }
    }
    int max_out = (int)av_rescale_rnd(swr_get_delay(a->swr, f->sample_rate) + f->nb_samples,
                                      SW_AUDIO_RATE, f->sample_rate, AV_ROUND_UP);
    size_t need = (size_t)max_out * SW_AUDIO_CHANNELS * sizeof(int16_t);
    if (need > a->out_cap) {
        uint8_t *nb = (uint8_t *)realloc(a->out, need);
        if (!nb) return -1;
        a->out = nb;
        a->out_cap = need;
    }
    uint8_t *dst = a->out;
    int got = swr_convert(a->swr, &dst, max_out, (const uint8_t **)f->extended_data,
                          f->nb_samples);
    if (got < 0) return -1;
    if (got == 0) return 0;
    size_t len = (size_t)got * SW_AUDIO_CHANNELS * sizeof(int16_t);
    uint8_t *pcm = (uint8_t *)malloc(len);
    if (!pcm) return -1;
    memcpy(pcm, a->out, len);
    *out_pcm = pcm;
    *out_len = len;
    return got;
}

int mf_sw_audio_next(mf_sw_audio *a, uint8_t **out_pcm, size_t *out_len, uint64_t *out_ts_100ns)
{
    if (!a) return -1;
    if (out_pcm) *out_pcm = NULL;
    if (out_len) *out_len = 0;
    if (out_ts_100ns) *out_ts_100ns = 0;

    for (int guard = 0; guard < 512; guard++) {
        int r = avcodec_receive_frame(a->c.dec, a->frame);
        if (r == 0) {
            uint8_t *pcm = NULL;
            size_t len = 0;
            int64_t pts = a->frame->best_effort_timestamp;
            if (pts == AV_NOPTS_VALUE) pts = a->frame->pts;
            uint64_t ts = sw_ctx_ts_100ns(&a->c, pts);
            int got = sw_audio_convert(a, &pcm, &len);
            av_frame_unref(a->frame);
            if (got < 0) return -1;
            if (got == 0) continue; /* resampler still buffering */
            a->frames++;
            if (out_pcm) *out_pcm = pcm; else free(pcm);
            if (out_len) *out_len = len;
            if (out_ts_100ns) *out_ts_100ns = ts;
            return 1;
        }
        if (r == AVERROR_EOF) return 0;
        if (r != AVERROR(EAGAIN)) {
            if (!a->err_logged) {
                char e[64];
                av_strerror(r, e, sizeof e);
                a->err_logged = 1;
                w64_log("[mf-sw] audio: receive_frame error %d (%s) after %u frames",
                        r, e, a->frames);
            }
            return -1;
        }
        sw_ctx_send_packet(&a->c);
    }
    return -1;
}

void mf_sw_audio_seek_us(mf_sw_audio *a, int64_t us)
{
    if (!a) return;
    sw_ctx_seek_us(&a->c, us);
    if (a->swr) swr_convert(a->swr, NULL, 0, NULL, 0); /* drop resampler tail */
    av_frame_unref(a->frame);
}

void mf_sw_audio_flush(mf_sw_audio *a)
{
    if (!a) return;
    sw_ctx_flush(&a->c);
    if (a->swr) swr_convert(a->swr, NULL, 0, NULL, 0);
    av_frame_unref(a->frame);
}

void mf_sw_audio_close(mf_sw_audio *a)
{
    if (!a) return;
    if (a->swr) swr_free(&a->swr);
    if (a->frame) av_frame_free(&a->frame);
    free(a->out);
    sw_ctx_close(&a->c);
    free(a);
}

#endif /* RE2_HAVE_FFMPEG */
