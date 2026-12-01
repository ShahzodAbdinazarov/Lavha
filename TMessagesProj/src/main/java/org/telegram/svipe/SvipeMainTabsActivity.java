package org.telegram.svipe;

import android.annotation.SuppressLint;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.PorterDuff;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.recyclerview.widget.RecyclerView;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.R;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.ActionBar.ThemeBind;
import org.telegram.ui.Components.BulletinFactory;
import org.telegram.ui.Components.LayoutHelper;
import org.telegram.ui.Components.RecyclerListView;
import org.telegram.ui.Components.Switch;
import org.telegram.ui.Components.UItem;
import org.telegram.ui.Components.UniversalAdapter;
import org.telegram.ui.Components.UniversalFragment;
import org.telegram.ui.Components.UniversalRecyclerView;

import java.util.ArrayList;

/**
 * Settings → Svipe → Bottom tabs: which tabs the bottom bar shows and in what order (SvipeMainTabs).
 * The list is the folder editor's: a drag handle to reorder, a switch to show or hide. Any tab may be
 * hidden, Chats too, but one always stays. The two buttons below put back Telegram's own tabs or
 * Svipe's. Every change is saved at once; the tabs follow when the user goes back to them.
 */
public class SvipeMainTabsActivity extends UniversalFragment {

    private static final int BUTTON_TELEGRAM = -100;
    private static final int BUTTON_SVIPE = -101;

    private ArrayList<SvipeMainTabs.Entry> entries;

    @Override
    public boolean onFragmentCreate() {
        entries = SvipeMainTabs.getEntries();
        return super.onFragmentCreate();
    }

    @Override
    public View createView(Context context) {
        final View view = super.createView(context);
        listView.listenReorder(this::whenReordered);
        listView.allowReorder(true);
        return view;
    }

    @Override
    protected CharSequence getTitle() {
        return LocaleController.getString(R.string.SvipeMainTabs);
    }

    @Override
    protected void fillItems(ArrayList<UItem> items, UniversalAdapter adapter) {
        items.add(UItem.asHeader(LocaleController.getString(R.string.SvipeMainTabsHeader)));
        adapter.reorderSectionStart();
        for (SvipeMainTabs.Entry e : entries) {
            if (!SvipeMainTabs.isOffered(currentAccount, e.kind)) continue;
            items.add(TabCell.Factory.of(e.kind, SvipeMainTabs.title(currentAccount, e.kind), e.visible));
        }
        adapter.reorderSectionEnd();
        items.add(UItem.asShadow(LocaleController.getString(R.string.SvipeMainTabsInfo)));
        items.add(UItem.asButton(BUTTON_TELEGRAM, R.drawable.msg_reset, LocaleController.getString(R.string.SvipeMainTabsTelegram)));
        items.add(UItem.asButton(BUTTON_SVIPE, R.drawable.msg_reset, LocaleController.getString(R.string.SvipeMainTabsSvipe)));
        items.add(UItem.asShadow(null));
    }

    @Override
    protected void onClick(UItem item, View view, int position, float x, float y) {
        if (item.id == BUTTON_TELEGRAM || item.id == BUTTON_SVIPE) {
            entries = item.id == BUTTON_TELEGRAM ? SvipeMainTabs.telegramDefault() : SvipeMainTabs.svipeDefault();
            SvipeMainTabs.setEntries(entries);
            entries = SvipeMainTabs.getEntries();
            listView.adapter.update(true);
            return;
        }
        if (!(view instanceof TabCell)) {
            return;
        }
        SvipeMainTabs.Entry entry = null;
        for (SvipeMainTabs.Entry e : entries) if (e.kind == item.id) entry = e;
        if (entry == null) {
            return;
        }
        if (entry.visible && visibleCount() <= 1) {
            // The last tab stays: there would be nothing left to open the app on.
            AndroidUtilities.shakeViewSpring(((TabCell) view).checkBox, 3);
            BulletinFactory.of(this).createSimpleBulletin(R.raw.chats_infotip, LocaleController.getString(R.string.SvipeMainTabsLastOne)).show();
            return;
        }
        entry.visible = !entry.visible;
        item.checked = entry.visible;
        ((TabCell) view).checkBox.setChecked(entry.visible, true);
        SvipeMainTabs.setEntries(entries);
    }

    private int visibleCount() {
        int n = 0;
        for (SvipeMainTabs.Entry e : entries) {
            if (e.visible && SvipeMainTabs.isOffered(currentAccount, e.kind)) n++;
        }
        return n;
    }

    private void whenReordered(int id, ArrayList<UItem> items) {
        final ArrayList<SvipeMainTabs.Entry> reordered = new ArrayList<>();
        for (UItem item : items) {
            for (SvipeMainTabs.Entry e : entries) if (e.kind == item.id) reordered.add(e);
        }
        // The kinds the list does not offer now (Contacts while News is Contacts) keep their switch.
        for (SvipeMainTabs.Entry e : entries) {
            if (!reordered.contains(e)) reordered.add(e);
        }
        entries = reordered;
        SvipeMainTabs.setEntries(entries);
    }

    @Override
    protected boolean onLongClick(UItem item, View view, int position, float x, float y) {
        return false;
    }

    /** A tab row: the folder editor's drag handle, the tab's name, a switch. */
    public static class TabCell extends FrameLayout {

        final ImageView moveImageView;
        final TextView textView;
        final Switch checkBox;
        private boolean needDivider;
        UniversalRecyclerView listView;

        @SuppressLint("ClickableViewAccessibility")
        public TabCell(Context context, Theme.ResourcesProvider resourcesProvider) {
            super(context);
            setWillNotDraw(false);

            moveImageView = new ImageView(context);
            moveImageView.setFocusable(false);
            moveImageView.setScaleType(ImageView.ScaleType.CENTER);
            moveImageView.setImageResource(R.drawable.list_reorder);
            ThemeBind.colorFilter(moveImageView, Theme.key_stickers_menu, PorterDuff.Mode.MULTIPLY);
            moveImageView.setContentDescription(LocaleController.getString(R.string.FilterReorder));
            moveImageView.setClickable(true);
            moveImageView.setOnTouchListener((v, event) -> {
                if (event.getAction() == MotionEvent.ACTION_DOWN && listView != null && listView.itemTouchHelper != null) {
                    final RecyclerView.ViewHolder holder = listView.getChildViewHolder(this);
                    if (holder != null) {
                        listView.itemTouchHelper.startDrag(holder);
                    }
                }
                return false;
            });
            addView(moveImageView, LayoutHelper.createFrame(48, 48, (LocaleController.isRTL ? Gravity.RIGHT : Gravity.LEFT) | Gravity.CENTER_VERTICAL, 7, 0, 6, 0));

            textView = new TextView(context);
            textView.setTextSize(16);
            textView.setLines(1);
            textView.setMaxLines(1);
            textView.setSingleLine(true);
            textView.setEllipsize(TextUtils.TruncateAt.END);
            textView.setGravity((LocaleController.isRTL ? Gravity.RIGHT : Gravity.LEFT) | Gravity.CENTER_VERTICAL);
            textView.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlackText, resourcesProvider));
            addView(textView, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT, (LocaleController.isRTL ? Gravity.RIGHT : Gravity.LEFT) | Gravity.CENTER_VERTICAL, LocaleController.isRTL ? 80 : 64, 0, LocaleController.isRTL ? 64 : 80, 0));

            checkBox = new Switch(context, resourcesProvider);
            checkBox.setColors(Theme.key_switchTrack, Theme.key_switchTrackChecked, Theme.key_windowBackgroundWhite, Theme.key_windowBackgroundWhite);
            checkBox.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
            addView(checkBox, LayoutHelper.createFrame(37, 20, (LocaleController.isRTL ? Gravity.LEFT : Gravity.RIGHT) | Gravity.CENTER_VERTICAL, 22, 0, 22, 0));
        }

        @Override
        protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
            super.onMeasure(MeasureSpec.makeMeasureSpec(MeasureSpec.getSize(widthMeasureSpec), MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(AndroidUtilities.dp(50) + (needDivider ? 1 : 0), MeasureSpec.EXACTLY));
        }

        void set(CharSequence text, boolean checked, boolean divider, boolean animated) {
            textView.setText(text);
            checkBox.setChecked(checked, animated);
            needDivider = divider;
            setContentDescription(text);
            invalidate();
        }

        @Override
        protected void onDraw(@NonNull Canvas canvas) {
            if (needDivider) {
                canvas.drawLine(LocaleController.isRTL ? 0 : AndroidUtilities.dp(64), getMeasuredHeight() - 1, getMeasuredWidth() - (LocaleController.isRTL ? AndroidUtilities.dp(64) : 0), getMeasuredHeight() - 1, Theme.dividerPaint);
            }
        }

        public static class Factory extends UItem.UItemFactory<TabCell> {
            static { setup(new Factory()); }

            @Override
            public TabCell createView(Context context, RecyclerListView listView, int currentAccount, int classGuid, Theme.ResourcesProvider resourcesProvider) {
                return new TabCell(context, resourcesProvider);
            }

            @Override
            public void bindView(View view, UItem item, boolean divider, UniversalAdapter adapter, UniversalRecyclerView listView) {
                final TabCell cell = (TabCell) view;
                cell.listView = listView;
                cell.set(item.text, item.checked, divider, false);
            }

            @Override
            public boolean contentsEquals(UItem a, UItem b) {
                return a.id == b.id && a.checked == b.checked && TextUtils.equals(a.text, b.text);
            }

            public static UItem of(int kind, CharSequence title, boolean checked) {
                final UItem item = UItem.ofFactory(Factory.class);
                item.id = kind;
                item.text = title;
                item.checked = checked;
                return item;
            }
        }
    }
}
