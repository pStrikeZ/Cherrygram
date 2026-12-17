package uz.unnarsx.cherrygram.profile;

import android.content.Context;
import android.graphics.Canvas;
import android.view.MotionEvent;
import android.view.View;
import android.widget.FrameLayout;

public class CGProfileAvatarEffectsLayout extends FrameLayout {

    public interface MusicPlayingCallback {
        void onMusicPlaying(boolean playing);
    }

    public CGProfileAvatarEffectsLayout(Context context) {
        super(context);
    }

    public void setGiftsView(
            int currentAccount,
            CGProfileGiftsView giftsView,
            View avatarGooey,
            View avatarContainer,
            View storyView,
            View topView,
            MusicPlayingCallback onMusicPlaying
    ) {
    }

    public void applyPatternPulse(Canvas canvas, View target) {
    }

    public boolean dispatchGiftTouch(MotionEvent ev) {
        return false;
    }

    public void setStoryRingDim(float dim) {
    }
}
