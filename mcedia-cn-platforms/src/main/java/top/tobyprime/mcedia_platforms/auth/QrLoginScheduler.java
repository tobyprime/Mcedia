package top.tobyprime.mcedia_platforms.auth;

import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;

/** 扫码登录轮询专用调度器：守护线程，游戏退出时不会被未结束的轮询拖住。 */
final class QrLoginScheduler {
    private QrLoginScheduler() {
    }

    static ScheduledExecutorService create(String threadName) {
        return Executors.newSingleThreadScheduledExecutor(runnable -> {
            var thread = new Thread(runnable, threadName);
            thread.setDaemon(true);
            return thread;
        });
    }
}
