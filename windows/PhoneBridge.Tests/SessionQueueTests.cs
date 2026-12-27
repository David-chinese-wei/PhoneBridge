using PhoneBridge.Core.Session;
using Xunit;

namespace PhoneBridge.Tests;

/// <summary>
/// 回归测试：BoundedQueue 满队列丢弃最旧项时不得多 Release 信号量。
/// 原实现每次 Enqueue 都 Release，满队列持续入队会导致 _signal 计数远超元素数，
/// 队列排空后 DequeueAsync 抛 "Queue empty."，触发 Session 的 send_failed 断开
/// （日志中表现为开启扬声器约 5 秒后必然断连）。
/// </summary>
public class SessionQueueTests
{
    [Fact]
    public async Task Enqueue_WhenFullAndDropping_DoesNotLeakSignalCount()
    {
        var queue = new BoundedQueue<int>(3);
        for (int i = 0; i < 3; i++)
        {
            Assert.False(queue.Enqueue(i, out _));
        }

        // 连续 20 次满队列入队（模拟扬声器 20ms 音频块洪峰）
        for (int i = 3; i < 23; i++)
        {
            Assert.True(queue.Enqueue(i, out int dropped));
            Assert.Equal(i - 3, dropped);
        }

        Assert.Equal(3, queue.Count);
        Assert.Equal(20, await queue.DequeueAsync(CancellationToken.None));
        Assert.Equal(21, await queue.DequeueAsync(CancellationToken.None));
        Assert.Equal(22, await queue.DequeueAsync(CancellationToken.None));

        // 队列已空：后续 Dequeue 必须等待取消，而不是抛 "Queue empty."
        using var cts = new CancellationTokenSource(TimeSpan.FromMilliseconds(80));
        await Assert.ThrowsAnyAsync<OperationCanceledException>(
            () => queue.DequeueAsync(cts.Token));
    }

    [Fact]
    public async Task Enqueue_ConcurrentProducersAndConsumers_NeverThrowsQueueEmpty()
    {
        const int capacity = 6; // 与 Session.AudioQueueCapacity 相同
        var queue = new BoundedQueue<int>(capacity);
        using var cts = new CancellationTokenSource(TimeSpan.FromSeconds(2));

        var consumers = Enumerable.Range(0, 2).Select(_ => Task.Run(async () =>
        {
            while (!cts.IsCancellationRequested)
            {
                try
                {
                    await queue.DequeueAsync(cts.Token);
                }
                catch (OperationCanceledException)
                {
                    break;
                }
            }
        })).ToArray();

        var producers = Enumerable.Range(0, 3).Select(p => Task.Run(() =>
        {
            for (int i = 0; i < 5000; i++)
            {
                queue.Enqueue(p * 10000 + i, out _);
            }
        })).ToArray();

        await Task.WhenAll(producers);
        await Task.Delay(50);
        cts.Cancel();
        await Task.WhenAll(consumers);

        Assert.Equal(0, queue.Count);
    }
}
