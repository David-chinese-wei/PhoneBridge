//
// Based on Microsoft Windows-Camera VirtualCamera sample (MIT License).
// Modified for PhoneBridge: frames are pulled from PhoneBridge.exe over a local TCP stream
// (NV12 frames, 16-byte header: "PBF1" + uint32 width + uint32 height + uint32 payloadBytes).
//
#pragma once
#ifndef SIMPLE_FRAME_GENERATOR_H
#define SIMPLE_FRAME_GENERATOR_H

class SimpleFrameGenerator
{
public:
    SimpleFrameGenerator() = default;
    ~SimpleFrameGenerator();

    HRESULT Initialize(_In_ IMFMediaType* pMediaType);

    HRESULT CreateFrame(
        _Inout_updates_bytes_(len) BYTE* pBuf,
        _In_ DWORD len,
        _In_ LONG pitch,
        _In_ ULONG rgbMask);

    /// 已到达的最新帧序号（每收到一帧完整 NV12 递增）。
    UINT32 FrameGeneration() const
    {
        return static_cast<UINT32>(InterlockedCompareExchange(
            const_cast<volatile LONG*>(&m_frameSeq), 0, 0));
    }

    /// 若自 lastGeneration 之后还没有新帧，最多等待 timeoutMs 毫秒（用于把样本请求节流到真实帧率）。
    void WaitForNextFrame(UINT32 lastGeneration, DWORD timeoutMs);

    // pixel format converter
    static void RGB24ToYUY2(int R, int G, int B, BYTE* pY, BYTE* pU, BYTE* pV);
    static void RGB24ToY(int R, int G, int B, BYTE* pY);
    static void RGB32ToNV12(BYTE RGB1[8], BYTE RGB2[8], BYTE* pY1, BYTE* pY2, BYTE* pUV);

    static HRESULT RGB32ToNV12Frame(_Inout_updates_bytes_(len) BYTE* pbBuff, ULONG cbBuff, long stride, UINT width, UINT height, BYTE* pbBuffOut, ULONG cbBuffOut, long strideOut);

private:
    static DWORD WINAPI _RecvThreadProc(LPVOID param);
    void _RecvLoop();
    void _StartReceiver();
    bool _RecvAll(SOCKET s, BYTE* buf, int len);

    UINT32 m_width = 0;
    UINT32 m_height = 0;
    GUID m_subType = GUID_NULL;

    CRITICAL_SECTION m_cs;
    bool m_csInit = false;
    HANDLE m_hThread = nullptr;
    HANDLE m_hFrameEvent = nullptr;
    SOCKET m_socket = INVALID_SOCKET;
    BYTE* m_frame = nullptr;
    UINT32 m_frameW = 0;
    UINT32 m_frameH = 0;
    bool m_hasFrame = false;
    volatile LONG m_frameSeq = 0;
    volatile LONG m_stopRequested = 0;
};

#endif
