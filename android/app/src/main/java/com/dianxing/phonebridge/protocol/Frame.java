package com.dianxing.phonebridge.protocol;

/** 单个协议帧（24 字节头 + 负载）。 */
public class Frame {
    public int type;
    public int channel;
    public int flags;
    /** uint32，以 long 保存低 32 位。 */
    public long seq;
    /** 微秒时间戳（Unix epoch），无意义时为 0。 */
    public long timestamp;
    public byte[] payload;

    public Frame() {
    }

    public Frame(int type, int channel, int flags, long timestamp, byte[] payload) {
        this.type = type;
        this.channel = channel;
        this.flags = flags;
        this.timestamp = timestamp;
        this.payload = payload == null ? new byte[0] : payload;
    }

    public String typeName() {
        return Protocol.typeName(type);
    }

    @Override
    public String toString() {
        return typeName() + "{ch=" + channel + ", flags=0x" + Integer.toHexString(flags)
                + ", seq=" + seq + ", ts=" + timestamp + ", len=" + (payload == null ? 0 : payload.length) + "}";
    }
}
