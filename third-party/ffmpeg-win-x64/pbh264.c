#include <stdint.h>
#include <stdlib.h>
#include <string.h>
#include <errno.h>
#include <libavcodec/avcodec.h>
#include <libavutil/mem.h>
#include <libswscale/swscale.h>

static AVCodecContext *g_ctx = NULL;
static AVPacket *g_pkt = NULL;
static AVFrame *g_frame = NULL;
static struct SwsContext *g_sws = NULL;
static uint8_t *g_bgra = NULL;
static int g_bgra_cap = 0;
static int g_w = 0;
static int g_h = 0;
static int g_ready = 0;

__declspec(dllexport) void pb_h264_close(void)
{
    if (g_sws) { sws_freeContext(g_sws); g_sws = NULL; }
    if (g_ctx) { avcodec_free_context(&g_ctx); g_ctx = NULL; }
    if (g_pkt) { av_packet_free(&g_pkt); g_pkt = NULL; }
    if (g_frame) { av_frame_free(&g_frame); g_frame = NULL; }
    if (g_bgra) { av_free(g_bgra); g_bgra = NULL; }
    g_bgra_cap = 0;
    g_w = g_h = 0;
    g_ready = 0;
}

__declspec(dllexport) int pb_h264_init(int threads)
{
    pb_h264_close();
    const AVCodec *codec = avcodec_find_decoder(AV_CODEC_ID_H264);
    if (!codec) return -1;
    g_ctx = avcodec_alloc_context3(codec);
    if (!g_ctx) return -2;
    g_ctx->thread_count = threads > 0 ? threads : 2;
    g_ctx->thread_type = FF_THREAD_SLICE;
    g_ctx->flags |= AV_CODEC_FLAG_LOW_DELAY;
    g_ctx->flags2 |= AV_CODEC_FLAG2_FAST;
    if (avcodec_open2(g_ctx, codec, NULL) < 0) {
        pb_h264_close();
        return -3;
    }
    g_pkt = av_packet_alloc();
    g_frame = av_frame_alloc();
    if (!g_pkt || !g_frame) { pb_h264_close(); return -4; }
    g_ready = 0;
    return 0;
}

__declspec(dllexport) void pb_h264_flush(void)
{
    if (g_ctx) avcodec_flush_buffers(g_ctx);
    g_ready = 0;
    if (g_pkt) av_packet_unref(g_pkt);
    if (g_frame) av_frame_unref(g_frame);
}

static int drain_decoded_frames(void)
{
    int got = 0;
    for (;;) {
        int rr = avcodec_receive_frame(g_ctx, g_frame);
        if (rr < 0) break;
        int w = g_frame->width;
        int h = g_frame->height;
        if (w > 0 && h > 0) {
            int need = w * h * 4;
            if (g_bgra_cap < need) {
                if (g_bgra) av_free(g_bgra);
                g_bgra = (uint8_t *)av_malloc((size_t)need + 64);
                if (!g_bgra) { g_bgra_cap = 0; av_frame_unref(g_frame); return -1; }
                g_bgra_cap = need + 64;
            }
            struct SwsContext *ns = sws_getCachedContext(g_sws, w, h, (enum AVPixelFormat)g_frame->format,
                                                         w, h, AV_PIX_FMT_BGRA, SWS_BILINEAR, NULL, NULL, NULL);
            if (ns) {
                g_sws = ns;
                uint8_t *dst[4] = { g_bgra, NULL, NULL, NULL };
                int stride[4] = { w * 4, 0, 0, 0 };
                sws_scale(g_sws, (const uint8_t *const *)g_frame->data, g_frame->linesize, 0, h, dst, stride);
                g_w = w;
                g_h = h;
                g_ready = 1;
                got++;
            }
        }
        av_frame_unref(g_frame);
    }
    return got;
}

/*
 * Decode one packet (Annex-B access unit).
 * Returns 1 ONLY when this call produced at least one newly decoded frame,
 * 0 when the packet was accepted but no new frame is ready yet, <0 on error.
 * Never returns 1 with stale pixels from an earlier packet.
 */
__declspec(dllexport) int pb_h264_decode(const uint8_t *data, int size)
{
    if (!g_ctx || !data || size <= 0) return -10;
    g_ready = 0;
    uint8_t *buf = (uint8_t *)av_malloc((size_t)size + AV_INPUT_BUFFER_PADDING_SIZE);
    if (!buf) return -11;
    memcpy(buf, data, (size_t)size);
    memset(buf + size, 0, AV_INPUT_BUFFER_PADDING_SIZE);
    if (av_packet_from_data(g_pkt, buf, size) < 0) {
        av_free(buf);
        return -12;
    }
    g_pkt->duration = 0;
    int sr = avcodec_send_packet(g_ctx, g_pkt);
    if (sr == AVERROR(EAGAIN)) {
        drain_decoded_frames();
        sr = avcodec_send_packet(g_ctx, g_pkt);
    }
    av_packet_unref(g_pkt); /* frees buf via av_free */

    int got = drain_decoded_frames();
    if (got < 0) return -13;
    if (g_ready) return 1;
    if (sr < 0 && sr != AVERROR(EAGAIN)) return -20;
    return 0;
}

__declspec(dllexport) int pb_h264_get_info(int *out_w, int *out_h)
{
    if (!g_ready) return 0;
    if (out_w) *out_w = g_w;
    if (out_h) *out_h = g_h;
    return 1;
}

__declspec(dllexport) int pb_h264_copy_bgra(uint8_t *dst, int dst_bytes)
{
    if (!g_ready || !g_bgra || dst_bytes < g_w * g_h * 4) return -1;
    memcpy(dst, g_bgra, (size_t)(g_w * g_h * 4));
    return g_w * g_h * 4;
}
