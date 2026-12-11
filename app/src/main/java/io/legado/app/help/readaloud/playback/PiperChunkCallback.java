package io.legado.app.help.readaloud.playback;

import kotlin.jvm.functions.Function1;

/**
 * sherpa-onnx JNI 以 "([F)Ljava/lang/Integer;" 查找回调方法；
 * Kotlin lambda 生成的是 invoke([F)I / invoke(Object)Object，会触发 NoSuchMethodError。
 * 该类保证存在返回装箱 Integer 的 invoke(float[])。
 */
public final class PiperChunkCallback implements Function1<float[], Integer> {

    public interface Sink {
        int onChunk(float[] samples);
    }

    private final Sink sink;

    public PiperChunkCallback(Sink sink) {
        this.sink = sink;
    }

    @Override
    public Integer invoke(float[] samples) {
        return sink.onChunk(samples);
    }
}
