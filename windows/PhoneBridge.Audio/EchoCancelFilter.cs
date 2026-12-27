namespace PhoneBridge.Audio;

/// <summary>
/// 回环回声消除（NLMS 自适应滤波，48kHz）：
/// 当 Windows 默认播放设备就是 VB-CABLE（CABLE Input）时，手机麦克风被写入 CABLE Input 作为虚拟麦克风，
/// 而“电脑声音回传”的 WASAPI 回环也从该设备采集，会把手机麦克风原样带回手机造成“麦克风从扬声器放出来”。
/// 本类以“实际写入 CABLE Input 的麦克风样本”为参考信号，用 NLMS 自适应估计延迟/增益并逐帧从回环中减去麦克风分量；
/// 与参考信号不相关的电脑音乐/系统声音不受影响。仅在回环设备是 VB-CABLE 时启用（Enabled=true）。
///
/// 参考时钟：每处理一帧回环，参考位置指针 _refPos 前进 1 个样本（与回环采集同钟），
/// 而不是与“麦克风块到达时刻”绑定，这样回声在滤波器抽头中的位置保持恒定，NLMS 才能收敛。
/// </summary>
public sealed class EchoCancelFilter
{
    private const int Taps = 4096;           // ≈85ms @48k，覆盖“写入→渲染→回环捕获”的引擎延迟
    private const int RefCapacity = 96000;   // 2s 参考环形缓冲
    private const float Mu = 0.55f;
    private const int AdaptMask = 1;         // 每 2 帧更新一次权重

    private readonly float[] _ring = new float[RefCapacity];
    private long _writeCount;
    private readonly object _refLock = new object();

    private readonly float[] _w = new float[Taps];
    private readonly float[] _xRing = new float[Taps];
    private int _xHead = Taps - 1;           // 最新样本所在下标
    private float _norm;                     // 窗口能量 Σ x^2
    private long _refPos = -1;               // 当前回环帧对应的参考时间位置
    private bool _primed;
    private int _adaptCounter;
    private long _starveFrames;              // 参考暂时耗尽（麦克风块未到/暂停）的连续帧数

    private void ResetFilterKeepEnabled()
    {
        Array.Clear(_w, 0, _w.Length);
        Array.Clear(_xRing, 0, _xRing.Length);
        _xHead = Taps - 1;
        _norm = 0f;
    }

    /// <summary>是否启用消除（仅在回环采集的是 VB-CABLE 时由 BridgeEngine 打开）。</summary>
    public volatile bool Enabled;

    /// <summary>已处理的回环帧数（用于诊断）。</summary>
    public long FramesProcessed;

    public void Reset()
    {
        lock (_refLock)
        {
            ResetFilterKeepEnabled();
        }

        _primed = false;
        _refPos = -1;
        _adaptCounter = 0;
        _starveFrames = 0;
    }

    /// <summary>手机麦克风样本写入设备后调用（已转换为 48kHz 单声道 float）。</summary>
    public void Feed(float[] mono, int count)
    {
        if (mono == null || count <= 0)
        {
            return;
        }

        lock (_refLock)
        {
            for (int i = 0; i < count; i++)
            {
                _ring[_writeCount % RefCapacity] = mono[i];
                _writeCount++;
            }

            System.Threading.Volatile.Write(ref _writeCount, _writeCount);
        }
    }

    /// <summary>
    /// 处理一帧回环样本（左右声道）。从 l/r 中减去估计出的手机麦克风回声分量。
    /// 仅由回环采集回调线程单线程调用。
    /// </summary>
    public void ProcessFrame(ref float l, ref float r)
    {
        if (!Enabled)
        {
            return;
        }

        if (!_primed)
        {
            _primed = true;
            // 参考时间轴比“最新写入”滞后一个 20ms 块：写入是成块到达的，回环时钟连续推进
            _refPos = System.Threading.Volatile.Read(ref _writeCount) - 960;
            _starveFrames = 0;
        }

        _refPos++;
        long wc = System.Threading.Volatile.Read(ref _writeCount);
        float ns;
        if (_refPos >= wc)
        {
            // 参考暂时耗尽（麦克风块未及时到达）：输入 0 并让指针停在最新样本处
            _starveFrames++;
            ns = 0f;
            _refPos = wc - 1;
        }
        else
        {
            if (_starveFrames > 2048)
            {
                // 长时间暂停后恢复：延迟关系已改变，重置滤波器重新收敛
                ResetFilterKeepEnabled();
                _refPos = wc - 960;
                if (_refPos > wc - 1)
                {
                    _refPos = wc - 1;
                }
            }

            _starveFrames = 0;
            long idxSample = _refPos;
            ns = idxSample >= 0 ? _ring[idxSample % RefCapacity] : 0f;
        }

        // 滑动窗口：加入最新参考样本，淘汰最旧样本
        _xHead++;
        if (_xHead >= Taps)
        {
            _xHead = 0;
        }

        float old = _xRing[_xHead];
        _xRing[_xHead] = ns;
        _norm += ns * ns - old * old;
        if (_norm < 0f)
        {
            _norm = 0f;
        }

        if (_norm < 1e-7f)
        {
            // 参考（手机麦克风）静音：没有需要消除的回声
            return;
        }

        float[] w = _w;
        float[] x = _xRing;
        int head = _xHead;

        // yhat = Σ w[k] * x[k]，x[k] 为环形缓冲中从 head 向回数第 k 个（k=0 最新）
        float yhat = 0f;
        int idx = head;
        for (int k = 0; k < Taps; k++)
        {
            yhat += w[k] * x[idx];
            idx--;
            if (idx < 0)
            {
                idx = Taps - 1;
            }
        }

        float y = 0.5f * (l + r);
        float e = y - yhat;

        if ((_adaptCounter++ & AdaptMask) == 0)
        {
            float g = Mu * e / (_norm + 1f);
            idx = head;
            for (int k = 0; k < Taps; k++)
            {
                w[k] += g * x[idx];
                idx--;
                if (idx < 0)
                {
                    idx = Taps - 1;
                }
            }
        }

        l -= yhat;
        r -= yhat;
        if (l > 1f) l = 1f;
        else if (l < -1f) l = -1f;
        if (r > 1f) r = 1f;
        else if (r < -1f) r = -1f;
        FramesProcessed++;
    }
}
