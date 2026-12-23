package uz.unnarsx.cherrygram.chats.ui;

import android.content.Context;
import android.view.View;
import android.widget.FrameLayout;

import org.telegram.ui.ActionBar.Theme;

public class MessageMenuGlassLayout extends FrameLayout {
    public MessageMenuGlassLayout(Context context, View content, boolean shadow, Theme.ResourcesProvider resourcesProvider) {
        super(context);
        if (content != null) {
            addView(content);
        }
    }
}
