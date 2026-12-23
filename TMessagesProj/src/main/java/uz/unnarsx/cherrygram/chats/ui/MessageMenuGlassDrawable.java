package uz.unnarsx.cherrygram.chats.ui;

import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;

import org.telegram.ui.ActionBar.Theme;

public class MessageMenuGlassDrawable {
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);

    public static int[] menuColors(Theme.ResourcesProvider resourcesProvider) {
        return new int[] { Theme.getColor(Theme.key_actionBarDefaultSubmenuBackground, resourcesProvider) };
    }

    public MessageMenuGlassDrawable(int[] colors) {
        paint.setColor(colors != null && colors.length > 0 ? colors[0] : 0xFF222222);
    }

    public void draw(Canvas canvas, RectF rect, float radius, float alpha) {
        paint.setAlpha((int) (255 * Math.max(0f, Math.min(1f, alpha))));
        canvas.drawRoundRect(rect, radius, radius, paint);
    }
}
