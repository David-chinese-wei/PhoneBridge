package com.dianxing.phonebridge.media;

import org.junit.Assert;
import org.junit.Test;

import java.io.ByteArrayOutputStream;

/**
 * 验证 H264Encoder 输出统一为 Annex-B 起始码格式：
 * 部分设备 MediaCodec 配置输出为 AVCC（4 字节长度前缀）时不能混入 Annex-B 码流。
 */
public class H264EncoderTest {

    private static byte[] avcc(byte[]... nals) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (byte[] nal : nals) {
            int n = nal.length;
            out.write((n >> 24) & 0xFF);
            out.write((n >> 16) & 0xFF);
            out.write((n >> 8) & 0xFF);
            out.write(n & 0xFF);
            out.write(nal, 0, nal.length);
        }
        return out.toByteArray();
    }

    @Test
    public void convertsAvccMultiNalToAnnexB() throws Exception {
        byte[] sps = new byte[] {0x67, 0x42, 0x00, 0x1f};
        byte[] pps = new byte[] {0x68, (byte) 0xce, 0x06, (byte) 0xe2};
        byte[] input = avcc(sps, pps);

        byte[] out = H264Encoder.ensureAnnexB(input);

        byte[] expected = new byte[] {
                0, 0, 0, 1, 0x67, 0x42, 0x00, 0x1f,
                0, 0, 0, 1, 0x68, (byte) 0xce, 0x06, (byte) 0xe2
        };
        Assert.assertArrayEquals(expected, out);
    }

    @Test
    public void keepsExistingFourByteStartCodeUnchanged() {
        byte[] annexB = new byte[] {0, 0, 0, 1, 0x65, 0x11, 0x22, (byte) 0x80};
        Assert.assertSame(annexB, H264Encoder.ensureAnnexB(annexB));
    }

    @Test
    public void keepsExistingThreeByteStartCodeUnchanged() {
        byte[] annexB = new byte[] {0, 0, 1, 0x65, 0x33};
        Assert.assertSame(annexB, H264Encoder.ensureAnnexB(annexB));
    }

    @Test
    public void returnsInvalidLengthPrefixedDataUnchanged() {
        // 长度字段声称 100 字节，实际只有 2 字节：应原样返回而不截断/抛异常
        byte[] broken = new byte[] {0, 0, 0, 100, 0x65, 0x11};
        Assert.assertSame(broken, H264Encoder.ensureAnnexB(broken));

        // 末尾残留不足 4 字节的尾巴：同样原样返回
        byte[] trailing = new byte[] {0, 0, 0, 2, 0x65, 0x11, 0x00};
        Assert.assertSame(trailing, H264Encoder.ensureAnnexB(trailing));
    }

    @Test
    public void handlesNullAndShortInputSafely() {
        Assert.assertNull(H264Encoder.ensureAnnexB(null));
        byte[] shortData = new byte[] {0, 0, 1};
        Assert.assertSame(shortData, H264Encoder.ensureAnnexB(shortData));
        Assert.assertEquals(0, H264Encoder.ensureAnnexB(new byte[0]).length);
    }

    @Test
    public void convertsNv21UvToNv12BySwappingAdjacentBytes() {
        // 4x4 图像：Y 16B，VU 8B = [V0,U0, V1,U1, V2,U2, V3,U3]
        byte[] nv21 = new byte[24];
        for (int i = 0; i < 16; i++) nv21[i] = (byte) (10 + i);
        for (int i = 0; i < 8; i++) nv21[16 + i] = (byte) (100 + i);
        byte[] nv12uv = H264Encoder.convertUvPayload(nv21, 4, 4, true, null);
        byte[] expected = new byte[] {101, 100, 103, 102, 105, 104, 107, 106};
        Assert.assertArrayEquals(expected, nv12uv);
        // 原 NV21 不被修改
        Assert.assertEquals(100, nv21[16]);
    }

    @Test
    public void convertsNv21UvToI420PlanarUAndV() {
        byte[] nv21 = new byte[24];
        for (int i = 0; i < 16; i++) nv21[i] = (byte) (10 + i);
        for (int i = 0; i < 8; i++) nv21[16 + i] = (byte) (100 + i);
        byte[] i420uv = H264Encoder.convertUvPayload(nv21, 4, 4, false, null);
        // 前 4 字节为 U 平面 [101,103,105,107]，后 4 字节为 V 平面 [100,102,104,106]
        byte[] expected = new byte[] {101, 103, 105, 107, 100, 102, 104, 106};
        Assert.assertArrayEquals(expected, i420uv);
    }
}
