package uz.unnarsx.cherrygram.chats.ui;

public class AnimUtils {
    public static long springDuration(float response, float damping) {
        return Math.max(150L, (long) (response * 1000f));
    }

    public static long getAnimDuration(long duration) {
        return duration;
    }

    public static float spring(float t, float response, float damping) {
        if (t <= 0f) return 0f;
        float denom = response > 0f ? response : 0.3f;
        float p = t / denom;
        return Math.min(1f, Math.max(0f, p));
    }
}
