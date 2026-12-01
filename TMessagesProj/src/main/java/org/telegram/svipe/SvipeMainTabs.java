package org.telegram.svipe;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Bundle;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.widget.ImageView;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.R;
import org.telegram.messenger.UserConfig;
import org.telegram.ui.ActionBar.ActionBarMenuItem;
import org.telegram.ui.ActionBar.ActionBarMenuSubItem;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.INavigationLayout;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.CallLogActivity;
import org.telegram.ui.Components.ItemOptions;
import org.telegram.ui.ContactsActivity;
import org.telegram.ui.DialogsActivity;
import org.telegram.ui.MainTabsActivity;
import org.telegram.ui.MusicActivity;
import org.telegram.ui.NewsActivity;
import org.telegram.ui.ProfileActivity;
import org.telegram.ui.ReelsActivity;
import org.telegram.ui.SettingsActivity;
import org.telegram.ui.SvipeSearchActivity;

import java.util.ArrayList;

/**
 * The bottom tabs: which of them are shown and in what order (settings: Svipe → Bottom tabs,
 * {@link SvipeMainTabsActivity}). One layout for the whole app, kept in SharedPreferences.
 *
 * <p>The pool: Chats, Lavha (reels), Video, Music, News, Contacts, Calls, Settings, Profile. News is
 * upstream's News-or-Contacts slot: while the server's {@code news_feed} config keeps News from the
 * account it IS Contacts (as upstream shows it), and the separate Contacts entry stands aside so the
 * same screen is never offered twice. Settings and Profile are both kept because upstream keeps them
 * apart too (SettingsActivity vs the user's own ProfileActivity).
 *
 * <p>Defaults, decided ONCE (the first time the tabs are built) and then saved:
 * <ul>
 *   <li>An existing Svipe user — any earlier Svipe use is on the device (a reels queue or watch
 *       history, the Music or Video tab opened; {@link #hasPriorSvipeUse}) — gets Chats, Lavha, News,
 *       Music, Profile. Video is hidden. (Calls stays in Music's place for a user who had turned the
 *       Calls tab on.)</li>
 *   <li>A new user — no saved layout and none of those markers — gets Telegram's own tabs: Chats,
 *       News (or Contacts), Settings, Profile, the rest hidden.</li>
 * </ul>
 * The markers are written only by the tab screens, which run after this decision, so a fresh
 * install cannot see them in time to be mistaken for an old one.
 *
 * <p>A hidden tab stays one tap away: every shown tab's screen lists the hidden ones in its ⋮ menu
 * ({@link #addTo}, {@link #addSubItems}, {@link #createMoreButton}); a tap opens the screen on its own.
 */
public final class SvipeMainTabs {

    public static final int CHATS = 0;
    public static final int REELS = 1;
    public static final int VIDEO = 2;
    public static final int MUSIC = 3;
    public static final int NEWS = 4;
    public static final int CONTACTS = 5;
    public static final int CALLS = 6;
    public static final int SETTINGS = 7;
    public static final int PROFILE = 8;
    public static final int COUNT = 9;

    private static final String[] NAMES = {"chats", "reels", "video", "music", "news", "contacts", "calls", "settings", "profile"};

    private static final String PREFS = "svipe_main_tabs";
    /** "chats,reels,-video,…": every kind once, in order; a leading '-' marks a hidden one. */
    public static final String KEY_LAYOUT = "layout";
    /** Which default the layout started from: "svipe" or "telegram" (for diagnosis only). */
    private static final String KEY_ORIGIN = "origin";
    private static final String KEY_FIX_NEWS_SLOT = "fix_news_slot";

    /** Sub-item ids in the ⋮ menus: clear of every id the tab screens use themselves. */
    private static final int SUB_ITEM_BASE = 0x5F7A00;

    public static final class Entry {
        public final int kind;
        public boolean visible;

        Entry(int kind, boolean visible) {
            this.kind = kind;
            this.visible = visible;
        }
    }

    private static ArrayList<Entry> entries;
    private static int version;

    private SvipeMainTabs() {
    }

    private static SharedPreferences prefs() {
        return ApplicationLoader.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    /** Bumped on every change, so a screen can tell its menu is stale. */
    public static int version() {
        return version;
    }

    // ---------------------------------------------------------------------------------------------
    // The stored layout

    /** All kinds in the user's order, with their switches. A copy. */
    public static synchronized ArrayList<Entry> getEntries() {
        ensureLoaded();
        final ArrayList<Entry> copy = new ArrayList<>(entries.size());
        for (Entry e : entries) copy.add(new Entry(e.kind, e.visible));
        return copy;
    }

    public static synchronized void setEntries(ArrayList<Entry> newEntries) {
        ensureLoaded();
        entries = normalize(newEntries);
        save(null);
    }

    private static void ensureLoaded() {
        if (entries != null) {
            return;
        }
        final SharedPreferences p = prefs();
        final String stored = p.getString(KEY_LAYOUT, null);
        if (stored != null) {
            entries = parse(stored);
            // 1.3.35 gave existing users News in Video's slot even when the server offers no News,
            // which shows Contacts there instead. Untouched layouts of that kind get Video back, once.
            if (!p.getBoolean(KEY_FIX_NEWS_SLOT, false)) {
                p.edit().putBoolean(KEY_FIX_NEWS_SLOT, true).apply();
                if ("svipe".equals(p.getString(KEY_ORIGIN, null))
                        && stored.equals(layoutString(svipeDefaultWithNews()))
                        && !MessagesController.getInstance(UserConfig.selectedAccount).newsFeedAllowed()) {
                    entries = svipeDefault();
                    save(null);
                }
            }
            return;
        }
        final boolean existing = hasPriorSvipeUse();
        entries = existing ? svipeDefault() : telegramDefault();
        save(existing ? "svipe" : "telegram");
    }

    private static String layoutString(ArrayList<Entry> list) {
        final StringBuilder sb = new StringBuilder();
        for (Entry e : list) {
            if (sb.length() > 0) sb.append(',');
            if (!e.visible) sb.append('-');
            sb.append(NAMES[e.kind]);
        }
        return sb.toString();
    }

    private static void save(String origin) {
        final SharedPreferences.Editor editor = prefs().edit().putString(KEY_LAYOUT, layoutString(entries));
        if (origin != null) {
            editor.putString(KEY_ORIGIN, origin);
        }
        editor.apply();
        version++;
    }

    private static ArrayList<Entry> parse(String stored) {
        final ArrayList<Entry> out = new ArrayList<>();
        for (String part : TextUtils.split(stored, ",")) {
            boolean visible = true;
            if (part.startsWith("-")) {
                visible = false;
                part = part.substring(1);
            }
            final int kind = kindOf(part);
            if (kind >= 0) out.add(new Entry(kind, visible));
        }
        return normalize(out);
    }

    /** Every kind exactly once (a kind missing from an older layout is appended hidden). */
    private static ArrayList<Entry> normalize(ArrayList<Entry> in) {
        final ArrayList<Entry> out = new ArrayList<>(COUNT);
        final boolean[] seen = new boolean[COUNT];
        if (in != null) {
            for (Entry e : in) {
                if (e == null || e.kind < 0 || e.kind >= COUNT || seen[e.kind]) continue;
                seen[e.kind] = true;
                out.add(new Entry(e.kind, e.visible));
            }
        }
        for (int k = 0; k < COUNT; k++) {
            if (!seen[k]) out.add(new Entry(k, false));
        }
        return out;
    }

    private static int kindOf(String name) {
        for (int i = 0; i < NAMES.length; i++) {
            if (NAMES[i].equals(name)) return i;
        }
        return -1;
    }

    /** Svipe's layout for its existing users: Chats, Lavha, News, Music, Profile. */
    public static ArrayList<Entry> svipeDefault() {
        return svipeDefault(MessagesController.getInstance(UserConfig.selectedAccount).newsFeedAllowed());
    }

    /** The layout 1.3.35 wrote for existing users, News regardless of the server. */
    private static ArrayList<Entry> svipeDefaultWithNews() {
        return svipeDefault(true);
    }

    private static ArrayList<Entry> svipeDefault(boolean news) {
        // Before this, Calls took Music's slot for a user who turned the Calls tab on; keep that.
        final boolean calls = UserConfig.getInstance(UserConfig.selectedAccount).showCallsTab;
        // News stands in Video's old slot only when the server offers it. Without News the NEWS kind
        // would show Telegram's fallback, Contacts — never a Svipe tab — so Video keeps its place.
        final ArrayList<Entry> out = new ArrayList<>();
        out.add(new Entry(CHATS, true));
        out.add(new Entry(REELS, true));
        out.add(new Entry(news ? NEWS : VIDEO, true));
        out.add(new Entry(calls ? CALLS : MUSIC, true));
        out.add(new Entry(PROFILE, true));
        out.add(new Entry(news ? VIDEO : NEWS, false));
        out.add(new Entry(calls ? MUSIC : CALLS, false));
        out.add(new Entry(CONTACTS, false));
        out.add(new Entry(SETTINGS, false));
        return out;
    }

    /** Telegram's own tabs (upstream MainTabsActivity): Chats, News or Contacts, Settings, Profile. */
    public static ArrayList<Entry> telegramDefault() {
        final ArrayList<Entry> out = new ArrayList<>();
        out.add(new Entry(CHATS, true));
        out.add(new Entry(NEWS, true));
        out.add(new Entry(SETTINGS, true));
        out.add(new Entry(PROFILE, true));
        out.add(new Entry(REELS, false));
        out.add(new Entry(VIDEO, false));
        out.add(new Entry(MUSIC, false));
        out.add(new Entry(CONTACTS, false));
        out.add(new Entry(CALLS, false));
        return out;
    }

    /**
     * Whether Svipe was used on this device before the tab layout existed: what the tab screens of
     * every earlier version leave behind in an account's settings (the reels queue is written at the
     * first start of the tabs, the rest by use). Login and app start write none of them.
     */
    static boolean hasPriorSvipeUse() {
        final String[] markers = {
                SvipeConfig.PREF_REEL_QUEUE,
                SvipeConfig.PREF_REEL_WATCHED,
                SvipeConfig.PREF_MUSIC_USED,
                SvipeConfig.PREF_VIDEO_USED,
        };
        for (int a = 0; a < UserConfig.MAX_ACCOUNT_COUNT; a++) {
            final SharedPreferences p = MessagesController.getMainSettings(a);
            for (String key : markers) {
                if (p.contains(key)) return true;
            }
        }
        return false;
    }

    // ---------------------------------------------------------------------------------------------
    // What is shown

    /** The kinds the account can be offered at all: News or Contacts, never both for the same screen. */
    public static boolean isOffered(int account, int kind) {
        if (kind == CONTACTS) {
            return MessagesController.getInstance(account).newsFeedAllowed();
        }
        return kind >= 0 && kind < COUNT;
    }

    /** The shown tabs, in order. Never empty. */
    public static synchronized int[] visibleKinds(int account) {
        ensureLoaded();
        final ArrayList<Integer> out = new ArrayList<>();
        for (Entry e : entries) {
            if (e.visible && isOffered(account, e.kind)) out.add(e.kind);
        }
        if (out.isEmpty()) {
            out.add(CHATS);
        }
        final int[] arr = new int[out.size()];
        for (int i = 0; i < arr.length; i++) arr[i] = out.get(i);
        return arr;
    }

    /** The hidden tabs, in the user's order: what the ⋮ menus list. */
    public static synchronized ArrayList<Integer> hiddenKinds(int account) {
        final int[] visible = visibleKinds(account);
        final ArrayList<Integer> out = new ArrayList<>();
        for (Entry e : entries) {
            if (!isOffered(account, e.kind)) continue;
            boolean shown = false;
            for (int k : visible) if (k == e.kind) shown = true;
            if (!shown) out.add(e.kind);
        }
        return out;
    }

    public static boolean isVisible(int account, int kind) {
        for (int k : visibleKinds(account)) if (k == kind) return true;
        return false;
    }

    /**
     * Shows or hides one tab (the Calls screen's own "Hide / Show in main tabs"). Calls shown the
     * upstream way takes the place of Settings when Settings is shown. Hiding the last shown tab is
     * refused: returns false.
     */
    public static synchronized boolean setVisible(int account, int kind, boolean visible) {
        ensureLoaded();
        Entry target = null;
        for (Entry e : entries) if (e.kind == kind) target = e;
        if (target == null || target.visible == visible) {
            return true;
        }
        if (!visible) {
            int shown = 0;
            for (Entry e : entries) if (e.visible && isOffered(account, e.kind)) shown++;
            if (shown <= 1) return false;
            target.visible = false;
        } else if (kind == CALLS) {
            int settingsAt = -1;
            for (int i = 0; i < entries.size(); i++) {
                if (entries.get(i).kind == SETTINGS && entries.get(i).visible) settingsAt = i;
            }
            target.visible = true;
            if (settingsAt >= 0) {
                entries.remove(target);
                final Entry settings = entries.get(settingsAt);
                settings.visible = false;
                entries.add(settingsAt, target);
            }
        } else {
            target.visible = true;
        }
        save(null);
        return true;
    }

    // ---------------------------------------------------------------------------------------------
    // Names, icons, screens

    public static String title(int account, int kind) {
        switch (kind) {
            case CHATS: return LocaleController.getString(R.string.MainTabsChats);
            case REELS: return LocaleController.getString(R.string.MainTabsReels);
            case VIDEO: return LocaleController.getString(R.string.MainTabsVideo);
            case MUSIC: return LocaleController.getString(R.string.MainTabsMusic);
            case NEWS:
                return MessagesController.getInstance(account).newsFeedAllowed()
                        ? LocaleController.getString(R.string.NewsTitle)
                        : LocaleController.getString(R.string.MainTabsContacts);
            case CONTACTS: return LocaleController.getString(R.string.MainTabsContacts);
            case CALLS: return LocaleController.getString(R.string.MainTabsCalls);
            case SETTINGS: return LocaleController.getString(R.string.Settings);
            case PROFILE: default: return LocaleController.getString(R.string.MainTabsProfile);
        }
    }

    public static int icon(int account, int kind) {
        switch (kind) {
            case CHATS: return R.drawable.msg_discussion;
            case REELS: return R.drawable.msg_played;
            case VIDEO: return R.drawable.msg_video;
            case MUSIC: return R.drawable.svipe_music_note;
            case NEWS:
                return MessagesController.getInstance(account).newsFeedAllowed() ? R.drawable.msg_channel : R.drawable.msg_contacts;
            case CONTACTS: return R.drawable.msg_contacts;
            case CALLS: return R.drawable.msg_calls;
            case SETTINGS: return R.drawable.msg_settings_old;
            case PROFILE: default: return R.drawable.msg_openprofile;
        }
    }

    /** The tab's screen on its own, to push over the tabs (it has no tab bar under it). */
    public static BaseFragment createScreen(int account, int kind) {
        switch (kind) {
            case CHATS:
                return new DialogsActivity(null);
            case REELS: {
                final Bundle args = new Bundle();
                args.putBoolean("standalone", true);
                return new ReelsActivity(args);
            }
            case VIDEO:
                return new SvipeSearchActivity(new Bundle());
            case MUSIC:
                return new MusicActivity(new Bundle());
            case NEWS:
                if (MessagesController.getInstance(account).newsFeedAllowed()) {
                    return new NewsActivity();
                }
                return new ContactsActivity(null);
            case CONTACTS:
                return new ContactsActivity(null);
            case CALLS:
                return new CallLogActivity();
            case SETTINGS:
                return new SettingsActivity();
            case PROFILE:
            default: {
                final Bundle args = new Bundle();
                args.putLong("user_id", UserConfig.getInstance(account).getClientUserId());
                args.putBoolean("my_profile", true);
                return new ProfileActivity(args);
            }
        }
    }

    /** Opens a tab from a menu: switched to when the tab bar has it, otherwise pushed on its own. */
    public static void open(BaseFragment from, int kind) {
        if (from == null) return;
        final INavigationLayout layout = from.getParentLayout();
        if (layout != null && layout.getFragmentStack() != null) {
            for (BaseFragment f : layout.getFragmentStack()) {
                if (f instanceof MainTabsActivity && ((MainTabsActivity) f).selectKind(kind)) {
                    return;
                }
            }
        }
        from.presentFragment(createScreen(from.getCurrentAccount(), kind));
    }

    // ---------------------------------------------------------------------------------------------
    // The ⋮ menus

    /** Adds the hidden tabs to an ItemOptions menu (with a gap after them). Returns how many. */
    public static int addTo(ItemOptions io, BaseFragment fragment, int... skip) {
        final ArrayList<Integer> hidden = hiddenKinds(fragment.getCurrentAccount());
        int added = 0;
        for (int kind : hidden) {
            boolean skipped = false;
            for (int s : skip) if (s == kind) skipped = true;
            if (skipped) continue;
            final int k = kind;
            io.add(icon(fragment.getCurrentAccount(), kind), title(fragment.getCurrentAccount(), kind), () -> open(fragment, k));
            added++;
        }
        return added;
    }

    /**
     * Adds one sub-item per kind to an existing ⋮ (all hidden for now); {@link #syncSubItems} shows
     * the ones whose tab is hidden. They come after the screen's own items.
     */
    public static void addSubItems(ActionBarMenuItem otherItem, BaseFragment fragment) {
        if (otherItem == null) return;
        for (int kind = 0; kind < COUNT; kind++) {
            final int k = kind;
            final ActionBarMenuSubItem cell = otherItem.addSubItem(SUB_ITEM_BASE + kind, icon(fragment.getCurrentAccount(), kind), title(fragment.getCurrentAccount(), kind));
            cell.setOnClickListener(v -> {
                otherItem.closeSubMenu();
                open(fragment, k);
            });
            otherItem.setSubItemShown(SUB_ITEM_BASE + kind, false);
        }
        syncSubItems(otherItem, fragment);
    }

    public static void syncSubItems(ActionBarMenuItem otherItem, BaseFragment fragment) {
        if (otherItem == null) return;
        final int account = fragment.getCurrentAccount();
        final ArrayList<Integer> hidden = hiddenKinds(account);
        for (int kind = 0; kind < COUNT; kind++) {
            final View cell = findSubItem(otherItem, SUB_ITEM_BASE + kind);
            if (cell == null) continue;
            if (cell instanceof ActionBarMenuSubItem) {
                ((ActionBarMenuSubItem) cell).setTextAndIcon(title(account, kind), icon(account, kind));
            }
            otherItem.setSubItemShown(SUB_ITEM_BASE + kind, hidden.contains(kind));
        }
    }

    private static View findSubItem(ActionBarMenuItem item, int id) {
        try {
            return item.getPopupLayout() == null ? null : item.getPopupLayout().findViewWithTag(id);
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * A ⋮ in a screen's own action-bar menu that holds only the hidden tabs: for a tab screen whose
     * menu has no ⋮ of its own. Shown only while a tab is hidden ({@link #syncMoreItem}).
     */
    public static org.telegram.ui.ActionBar.SimpleActionBarMenuItem addMoreItem(org.telegram.ui.ActionBar.SimpleActionBarMenu menu, int id, BaseFragment fragment) {
        final org.telegram.ui.ActionBar.SimpleActionBarMenuItem item = menu.addItem(id, R.drawable.ic_ab_other);
        item.setContentDescription(LocaleController.getString(R.string.AccDescrMoreOptions));
        addSubItems(item, fragment);
        syncMoreItem(item, fragment);
        return item;
    }

    public static void syncMoreItem(org.telegram.ui.ActionBar.SimpleActionBarMenuItem item, BaseFragment fragment) {
        if (item == null) return;
        syncSubItems(item, fragment);
        item.setShown(!hiddenKinds(fragment.getCurrentAccount()).isEmpty(), false);
    }

    /**
     * A ⋮ inside a search pill ({@link org.telegram.ui.Components.FragmentSearchField#addAdditionalIcon},
     * where Chats keeps its own extra icon): for the tab screens whose top is only a search pill (Video,
     * Music). A tap lists the hidden tabs; shown only while a tab is hidden ({@link #updateMoreButton}).
     */
    public static ActionBarMenuItem createPillMoreItem(Context context, BaseFragment fragment) {
        final ActionBarMenuItem item = new ActionBarMenuItem(context, null, 0, Theme.getColor(Theme.key_windowBackgroundWhiteBlackText, fragment.getResourceProvider()), fragment.getResourceProvider());
        item.setIcon(R.drawable.ic_ab_other);
        item.setContentDescription(LocaleController.getString(R.string.AccDescrMoreOptions));
        item.setLayoutParams(new android.widget.LinearLayout.LayoutParams(AndroidUtilities.dp(40), android.view.ViewGroup.LayoutParams.MATCH_PARENT));
        item.setOnClickListener(v -> showHiddenTabs(fragment, item));
        updateMoreButton(item, fragment);
        return item;
    }

    /** The hidden tabs in an ItemOptions menu under {@code anchor}. */
    public static void showHiddenTabs(BaseFragment fragment, View anchor) {
        final ItemOptions io = ItemOptions.makeOptions(fragment, anchor);
        if (addTo(io, fragment) > 0) {
            io.setGravity(Gravity.RIGHT);
            io.show();
        }
    }

    /**
     * A ⋮ for a tab screen that has no action-bar menu at all: shown only while a tab is hidden; a tap lists the hidden
     * tabs. {@code light} for a screen drawn over video (reels).
     */
    public static ImageView createMoreButton(Context context, BaseFragment fragment, boolean light) {
        final ImageView button = new ImageView(context);
        button.setScaleType(ImageView.ScaleType.CENTER);
        button.setImageResource(R.drawable.ic_ab_other);
        final int color = light ? 0xFFFFFFFF : Theme.getColor(Theme.key_actionBarDefaultIcon, fragment.getResourceProvider());
        button.setColorFilter(new android.graphics.PorterDuffColorFilter(color, android.graphics.PorterDuff.Mode.SRC_IN));
        button.setBackground(Theme.createSelectorDrawable(light ? 0x33FFFFFF : Theme.getColor(Theme.key_actionBarDefaultSelector, fragment.getResourceProvider()), Theme.RIPPLE_MASK_CIRCLE_20DP));
        button.setContentDescription(LocaleController.getString(R.string.AccDescrMoreOptions));
        button.setOnClickListener(v -> showHiddenTabs(fragment, button));
        updateMoreButton(button, fragment);
        return button;
    }

    /** Shows the ⋮ only while something is hidden. Returns whether it is shown. */
    public static boolean updateMoreButton(View button, BaseFragment fragment) {
        if (button == null) return false;
        final boolean show = !hiddenKinds(fragment.getCurrentAccount()).isEmpty();
        button.setVisibility(show ? View.VISIBLE : View.GONE);
        return show;
    }
}
