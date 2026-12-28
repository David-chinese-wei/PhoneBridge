package com.dianxing.phonebridge.media;

import com.dianxing.phonebridge.protocol.Messages;

/** 摄像头采集引擎统一回调（Camera1Streamer / Camera2Streamer 共用）。 */
public interface CameraCallback {
    /** 一帧完整 JPEG（采集时刻的 Unix 微秒）。 */
    void onFrame(byte[] jpeg, long timestampUs);

    /** H.264 硬编输出（Annex-B，关键帧前已带 SPS/PPS）；不支持硬编的相机无需实现。 */
    default void onH264Frame(byte[] h264, long timestampUs, boolean keyframe) {
    }

    /** 采集端丢弃了一帧（节流丢帧或编码积压丢帧），用于真实丢帧统计。 */
    void onFrameDropped();

    /** 相机已成功开启并开始出帧。 */
    void onStarted(Messages.VideoConfig actual, String engineName);

    /** 启动/运行失败；code 取协议错误码（camera_failed / camera_in_use 等）。 */
    void onError(String code, String message);

    void onLog(String msg);
}
