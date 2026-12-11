package top.tobyprime.mcedia.api.audio;

import org.jetbrains.annotations.NotNull;

/**
 * 播放器输出音频的声源。
 * <p>
 * 播放器在声音 tick 中按「播放/暂停 → {@link #upload(AudioFrame)} → {@link #tick()} → 读取播放时间与结束状态」的顺序调用，
 * 且可能在持有播放器内部锁时调用。实现不应同步等待其他线程（例如音频设备线程）：
 * 采样可以先缓存，在 {@link #tick()} 时统一提交；查询方法应返回最近一次缓存的值。
 */
public interface AudioSource {
    /**
     * 每个声音 tick 调用一次，在本 tick 的全部 {@link #upload(AudioFrame)} 之后调用；
     * 实现可以在此把状态更新与已缓存的采样合并提交。
     */
    void tick();

    /**
     * 上传一帧音频。调用返回后帧会被关闭，实现需要在返回前复制所需数据。
     */
    void upload(@NotNull AudioFrame frame);

    /**
     * 是否还能接收新的音频帧，应快速返回而不阻塞。
     */
    boolean getRequiredFrame();
    /**
     * 当前播放时间（us），小于 0 表示未知。应返回缓存值而不阻塞。
     */
    long getPlaytime();

    /**
     * 暂停播放
     */
    void pause();

    /**
     * 开始播放
     */
    void play();

    /**
     * 设置播放速度
     */
    void setSpeed(double speed);

    /**
     * 当切换视频时、跳转播放时，清空待播放的缓冲区。可能在非声音线程调用，不应阻塞。
     */
    void clear();

    /**
     * 已排队的音频是否全部播放完毕。应返回缓存值而不阻塞。
     */
    boolean isEnded();

    /**
     * 设置此声源的音量增益。
     *
     * @param gain 增益值，[0, 4]，1.0 为原始音量
     */
    void setVolume(float gain);

    /**
     * 获取此声源的音量增益。
     */
    float getVolume();
}
