package ai;

import ai.pro.AiProConfig;

import java.util.Locale;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * JSON 模式健康状态：JSON 模式连续返回空白时进入冷却，
 * 冷却期使用无 response_format 的 JSON 提示请求，冷却后探测恢复。
 */
public final class AiJsonModePolicy {

    public static final String MODE_AUTO = "auto";
    public static final String MODE_ON = "on";
    public static final String MODE_OFF = "off";

    private final String mode;
    private final long cooldownMs;
    private final AtomicInteger consecutiveBlank = new AtomicInteger();
    private volatile long unhealthyUntil;

    public AiJsonModePolicy(AiProConfig config) {
        String configured = config == null
                ? MODE_AUTO : config.getString("ai.pro.json.mode");
        String value = configured == null
                ? MODE_AUTO : configured.trim().toLowerCase(Locale.ROOT);
        if (!MODE_ON.equals(value) && !MODE_OFF.equals(value)) {
            value = MODE_AUTO;
        }
        this.mode = value;
        this.cooldownMs = config == null ? 600_000L
                : Math.max(1_000L, config.getInt(
                "ai.pro.json.cooldownMs"));
    }

    public boolean shouldUseJsonMode() {
        if (MODE_ON.equals(mode)) {
            return true;
        }
        if (MODE_OFF.equals(mode)) {
            return false;
        }
        return System.currentTimeMillis() >= unhealthyUntil;
    }

    public void onBlank() {
        consecutiveBlank.incrementAndGet();
        if (MODE_AUTO.equals(mode)) {
            unhealthyUntil = System.currentTimeMillis() + cooldownMs;
        }
    }

    public void onSuccess() {
        consecutiveBlank.set(0);
        unhealthyUntil = 0L;
    }

    public String mode() {
        return mode;
    }

    public int consecutiveBlank() {
        return consecutiveBlank.get();
    }

    public long unhealthyUntil() {
        return unhealthyUntil;
    }
}
