package io.legado.app.help.readaloud.playback;

import kotlin.jvm.functions.Function1;

/**
 * 临时 Spike A 辅助：sherpa-onnx JNI 以 "([F)Ljava/lang/Integer;" 查找回调方法，
 * Kotlin lambda 生成的是 invoke([F)I / invoke(Object)Object，会触发 NoSuchMethodError。
 * 用 Java 实现保证返回 Integer 的 invoke 方法签名。
 * 验证后删除，不合并。
 */
public final class StreamingCallback implements Function1<float[], Integer> {

    public interface Sink {
        int onChunk(float[] samples);
    }

    private final Sink sink;
    private int calls = 0;

    public StreamingCallback(Sink sink) {
        this.sink = sink;
    }

    @Override
    public Integer invoke(float[] samples) {
        calls++;
        return sink.onChunk(samples);
    }

    public int getCalls() {
        return calls;
    }
}
