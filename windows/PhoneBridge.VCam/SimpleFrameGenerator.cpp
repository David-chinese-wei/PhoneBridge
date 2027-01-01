//
// Based on Microsoft Windows-Camera VirtualCamera sample (MIT License).
// Modified for PhoneBridge: frames are pulled from PhoneBridge.exe over a local TCP stream
// (NV12 frames, 16-byte header: "PBF1" + uint32 width + uint32 height + uint32 payloadBytes).
//
#include "pch.h"

namespace
{
    constexpr USHORT kPhoneBridgeFramePort = 47812;
}

SimpleFrameGenerator::~SimpleFrameGenerator()
{
    // 先通知接收线程退出（接收带 200ms 超时，能及时看到停止标志），再释放它仍在使用的资源。
    InterlockedExchange(&m_stopRequested, 1);
    if (m_hThread != nullptr)
    {
        WaitForSingleObject(m_hThread, INFINITE);
        CloseHandle(m_hThread);
        m_hThread = nullptr;
    }
    if (m_hFrameEvent != nullptr)
    {
        CloseHandle(m_hFrameEvent);
        m_hFrameEvent = nullptr;
    }
    if (m_frame != nullptr)
    {
        CoTaskMemFree(m_frame);
        m_frame = nullptr;
    }
    if (m_csInit)
    {
        DeleteCriticalSection(&m_cs);
        m_csInit = false;
    }
}

HRESULT SimpleFrameGenerator::Initialize(_In_ IMFMediaType* pMediaType)
{
    RETURN_HR_IF_NULL(E_INVALIDARG, pMediaType);

    RETURN_IF_FAILED(pMediaType->GetGUID(MF_MT_SUBTYPE, &m_subType));
    if (m_subType != MFVideoFormat_RGB32 && m_subType != MFVideoFormat_NV12)
    {
        RETURN_HR_MSG(MF_E_UNSUPPORTED_FORMAT, "Unsupported format: %s", winrt::to_hstring(m_subType).data());
    }
    MFGetAttributeSize(pMediaType, MF_MT_FRAME_SIZE, &m_width, &m_height);
    if (!m_csInit)
    {
        InitializeCriticalSection(&m_cs);
        m_csInit = true;
    }
    if (m_hFrameEvent == nullptr)
    {
        m_hFrameEvent = CreateEventW(nullptr, FALSE, FALSE, nullptr);
    }
    _StartReceiver();
    return S_OK;
}

void SimpleFrameGenerator::_StartReceiver()
{
    if (m_hThread != nullptr)
    {
        return;
    }
    m_hThread = CreateThread(nullptr, 0, &SimpleFrameGenerator::_RecvThreadProc, this, 0, nullptr);
}

DWORD WINAPI SimpleFrameGenerator::_RecvThreadProc(LPVOID param)
{
    reinterpret_cast<SimpleFrameGenerator*>(param)->_RecvLoop();
    return 0;
}

bool SimpleFrameGenerator::_RecvAll(SOCKET s, BYTE* buf, int len)
{
    int got = 0;
    while (got < len)
    {
        int r = recv(s, reinterpret_cast<char*>(buf + got), len - got, 0);
        if (r > 0)
        {
            got += r;
            continue;
        }
        if (r == 0)
        {
            return false;
        }
        int err = WSAGetLastError();
        if (err == WSAETIMEDOUT)
        {
            // 200ms 无数据只说明暂时没有新帧，继续等；停止标志置位时立即退出。
            if (m_stopRequested)
            {
                return false;
            }
            continue;
        }
        if (err == WSAEWOULDBLOCK)
        {
            continue;
        }
        return false;
    }
    return true;
}

void SimpleFrameGenerator::WaitForNextFrame(UINT32 lastGeneration, DWORD timeoutMs)
{
    if (FrameGeneration() != lastGeneration)
    {
        return;
    }
    if (m_hFrameEvent != nullptr)
    {
        WaitForSingleObject(m_hFrameEvent, timeoutMs);
    }
    else
    {
        Sleep(timeoutMs);
    }
}

void SimpleFrameGenerator::_RecvLoop()
{
    WSADATA wsa;
    if (WSAStartup(MAKEWORD(2, 2), &wsa) != 0)
    {
        return;
    }

    while (!m_stopRequested)
    {
        SOCKET s = socket(AF_INET, SOCK_STREAM, IPPROTO_TCP);
        if (s == INVALID_SOCKET)
        {
            Sleep(200);
            continue;
        }
        // 接收超时，便于停止时尽快退出（帧间空闲不算断线）
        DWORD recvTimeoutMs = 200;
        setsockopt(s, SOL_SOCKET, SO_RCVTIMEO,
            reinterpret_cast<const char*>(&recvTimeoutMs), sizeof(recvTimeoutMs));
        sockaddr_in addr{};
        addr.sin_family = AF_INET;
        addr.sin_port = htons(kPhoneBridgeFramePort);
        addr.sin_addr.s_addr = htonl(INADDR_LOOPBACK);
        if (connect(s, reinterpret_cast<sockaddr*>(&addr), sizeof(addr)) != 0)
        {
            closesocket(s);
            if (m_stopRequested)
            {
                break;
            }
            Sleep(200);
            continue;
        }

        int nodelay = 1;
        setsockopt(s, IPPROTO_TCP, TCP_NODELAY, reinterpret_cast<const char*>(&nodelay), sizeof(nodelay));

        {
            EnterCriticalSection(&m_cs);
            if (m_stopRequested)
            {
                LeaveCriticalSection(&m_cs);
                closesocket(s);
                break;
            }
            m_socket = s;
            LeaveCriticalSection(&m_cs);
        }

        while (!m_stopRequested)
        {
            BYTE header[16];
            if (!_RecvAll(s, header, 16))
            {
                break;
            }
            if (header[0] != 'P' || header[1] != 'B' || header[2] != 'F' || header[3] != '1')
            {
                break;
            }
            UINT32 w = 0, h = 0, payload = 0;
            memcpy(&w, header + 4, 4);
            memcpy(&h, header + 8, 4);
            memcpy(&payload, header + 12, 4);
            if (w == 0 || h == 0 || w > 4096 || h > 4096 || payload != w * h * 3 / 2)
            {
                break;
            }
            BYTE* tmp = static_cast<BYTE*>(CoTaskMemAlloc(payload));
            if (tmp == nullptr)
            {
                break;
            }
            if (!_RecvAll(s, tmp, static_cast<int>(payload)))
            {
                CoTaskMemFree(tmp);
                break;
            }
            EnterCriticalSection(&m_cs);
            if (m_frame != nullptr)
            {
                CoTaskMemFree(m_frame);
            }
            m_frame = tmp;
            m_frameW = w;
            m_frameH = h;
            m_hasFrame = true;
            InterlockedIncrement(&m_frameSeq);
            LeaveCriticalSection(&m_cs);
            if (m_hFrameEvent != nullptr)
            {
                SetEvent(m_hFrameEvent);
            }
        }

        {
            EnterCriticalSection(&m_cs);
            if (m_socket == s)
            {
                m_socket = INVALID_SOCKET;
            }
            LeaveCriticalSection(&m_cs);
        }
        closesocket(s);
        if (!m_stopRequested)
        {
            Sleep(100);
        }
    }
    WSACleanup();
}

HRESULT SimpleFrameGenerator::CreateFrame(
    _Inout_updates_bytes_(len) BYTE* pBuf,
    _In_ DWORD len,
    _In_ LONG pitch,
    _In_ ULONG rgbMask)
{
    (void)rgbMask;
    RETURN_HR_IF_NULL(E_INVALIDARG, pBuf);
    if (m_width == 0 || m_height == 0)
    {
        return E_UNEXPECTED;
    }

    const LONG absPitch = pitch < 0 ? -pitch : pitch;
    const DWORD nv12Size = m_width * m_height * 3 / 2;

    // 复制一份当前最新帧（若尺寸匹配），避免持锁做像素转换
    BYTE* local = static_cast<BYTE*>(CoTaskMemAlloc(nv12Size));
    RETURN_IF_NULL_ALLOC(local);
    bool have = false;
    if (m_csInit)
    {
        EnterCriticalSection(&m_cs);
        if (m_hasFrame && m_frame != nullptr && m_frameW == m_width && m_frameH == m_height)
        {
            memcpy(local, m_frame, nv12Size);
            have = true;
        }
        LeaveCriticalSection(&m_cs);
    }

    if (!have)
    {
        memset(local, 0, nv12Size);
    }

    HRESULT hr = S_OK;
    if (m_subType == MFVideoFormat_NV12)
    {
        const DWORD need = static_cast<DWORD>(absPitch) * m_height * 3 / 2;
        if (len < need)
        {
            hr = HRESULT_FROM_WIN32(ERROR_INSUFFICIENT_BUFFER);
        }
        else
        {
            // Y 平面
            for (UINT32 r = 0; r < m_height; r++)
            {
                memcpy(pBuf + r * absPitch, local + r * m_width, m_width);
            }
            // UV 平面（交错）
            const BYTE* uvSrc = local + m_width * m_height;
            for (UINT32 r = 0; r < m_height / 2; r++)
            {
                memcpy(pBuf + (m_height + r) * absPitch, uvSrc + r * m_width, m_width);
            }
        }
    }
    else if (m_subType == MFVideoFormat_RGB32)
    {
        const DWORD need = static_cast<DWORD>(absPitch) * m_height;
        if (len < need)
        {
            hr = HRESULT_FROM_WIN32(ERROR_INSUFFICIENT_BUFFER);
        }
        else
        {
            const BYTE* yPlane = local;
            const BYTE* uvPlane = local + m_width * m_height;
            for (UINT32 r = 0; r < m_height; r++)
            {
                BYTE* dst = pBuf + r * absPitch;
                const BYTE* yRow = yPlane + r * m_width;
                const BYTE* uvRow = uvPlane + (r / 2) * m_width;
                for (UINT32 c = 0; c < m_width; c++)
                {
                    int y = yRow[c];
                    int u = uvRow[(c / 2) * 2] - 128;
                    int v = uvRow[(c / 2) * 2 + 1] - 128;
                    int r8 = y + ((1436 * v) >> 10);
                    int g8 = y - ((352 * u + 731 * v) >> 10);
                    int b8 = y + ((1815 * u) >> 10);
                    r8 = r8 < 0 ? 0 : (r8 > 255 ? 255 : r8);
                    g8 = g8 < 0 ? 0 : (g8 > 255 ? 255 : g8);
                    b8 = b8 < 0 ? 0 : (b8 > 255 ? 255 : b8);
                    dst[c * 4 + 0] = static_cast<BYTE>(b8);
                    dst[c * 4 + 1] = static_cast<BYTE>(g8);
                    dst[c * 4 + 2] = static_cast<BYTE>(r8);
                    dst[c * 4 + 3] = 255;
                }
            }
        }
    }
    else
    {
        hr = MF_E_UNSUPPORTED_FORMAT;
    }

    CoTaskMemFree(local);
    return hr;
}

//////////////////////////////////////////////////
// pixelFormatConverter

void SimpleFrameGenerator::RGB24ToYUY2(int R, int G, int B, BYTE* pY, BYTE* pU, BYTE* pV)
{
    *pY = ((66 * R + 129 * G + 25 * B + 128) >> 8) + 16;
    *pU = ((-38 * R - 74 * G + 112 * B + 128) >> 8) + 128;
    *pV = ((112 * R - 94 * G - 18 * B + 128) >> 8) + 128;
}

void SimpleFrameGenerator::RGB24ToY(int R, int G, int B, BYTE* pY)
{
    *pY = ((66 * R + 129 * G + 25 * B + 128) >> 8) + 16;
}

void SimpleFrameGenerator::RGB32ToNV12(BYTE RGB1[8], BYTE RGB2[8], BYTE* pY1, BYTE* pY2, BYTE* pUV)
{
    RGB24ToYUY2(RGB1[2], RGB1[1], RGB1[0], pY1, pUV, pUV + 1);
    RGB24ToY(RGB1[6], RGB1[5], RGB1[4], pY1 + 1);
    RGB24ToYUY2(RGB2[2], RGB2[1], RGB2[0], pY2, pUV, pUV + 1);
    RGB24ToY(RGB2[6], RGB2[5], RGB2[4], pY2 + 1);
};

//////////////////////////////////////////////////
// FrameFormatConverter

HRESULT SimpleFrameGenerator::RGB32ToNV12Frame(_Inout_updates_bytes_(len) BYTE* pbBuff, ULONG cbBuff, long stride, UINT width, UINT height, BYTE* pbBuffOut, ULONG cbBuffOut, long strideOut)
{
    do
    {
        RETURN_HR_IF(E_UNEXPECTED, width * 4 * height > cbBuff);
        RETURN_HR_IF(E_UNEXPECTED, width * 1.5 * height > cbBuffOut);
        RETURN_HR_IF_NULL(E_INVALIDARG, pbBuff);

        RETURN_HR_IF_NULL(E_INVALIDARG, pbBuffOut);
        for (DWORD h = 0; h < height - 1; h += 2)
        {
            BYTE* pRGB1 = h * stride + pbBuff;
            BYTE* pRGB2 = (h + 1) * stride + pbBuff;
            BYTE* pY1 = h * strideOut + pbBuffOut;
            BYTE* pY2 = (h + 1) * strideOut + pbBuffOut;
            BYTE* pUV = (h / 2 + height) * strideOut + pbBuffOut;

            for (DWORD w = 0; w < width; w += 2)
            {
                RGB32ToNV12(pRGB1, pRGB2, pY1, pY2, pUV);
                pRGB1 += 8;
                pRGB2 += 8;
                pY1 += 2;
                pY2 += 2;
                pUV += 2;
            }
        }
    } while (FALSE);

    return S_OK;
}
