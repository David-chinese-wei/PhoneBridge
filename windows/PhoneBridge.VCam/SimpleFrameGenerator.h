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

    // pixel format converter
    static void RGB24ToYUY2(int R, int G, int B, BYTE* pY, BYTE* pU, BYTE* pV);
    static void RGB24ToY(int R, int G, int B, BYTE* pY);
    static void RGB32ToNV12(BYTE RGB1[8], BYTE RGB2[8], BYTE* pY1, BYTE* pY2, BYTE* pUV);

    static HRESULT RGB32ToNV12Frame(_Inout_updates_bytes_(len) BYTE* pbBuff, ULONG cbBuff, long stride, UINT width, UINT height, BYTE* pbBuffOut, ULONG cbBuffOut, long strideOut);

private:
    static DWORD WINAPI _RecvThreadProc(LPVOID param);
    void _RecvLoop();
    void _StartReceiver();

    UINT32 m_width = 0;
    UINT32 m_height = 0;
    GUID m_subType = GUID_NULL;

    CRITICAL_SECTION m_cs;
    bool m_csInit = false;
    HANDLE m_hThread = nullptr;
    BYTE* m_frame = nullptr;
    UINT32 m_frameW = 0;
    UINT32 m_frameH = 0;
    bool m_hasFrame = false;
};

#endif
