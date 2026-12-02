package io.github.q7nm.spark.gui.chat;

import io.github.q7nm.spark.gui.widgets.UiUpdates;
import io.github.q7nm.spark.gui.widgets.ConnectionRoute;

import io.github.q7nm.spark.gui.widgets.GtkMotion;
import io.github.q7nm.spark.gui.widgets.SparkIcons;
import io.github.q7nm.spark.gui.widgets.AvatarView;

import java.util.Arrays;
import org.gnome.gtk.Align;
import org.gnome.gtk.Box;
import org.gnome.gtk.Button;
import org.gnome.gtk.CssProvider;
import org.gnome.gtk.Entry;
import org.gnome.gtk.Gtk;
import org.gnome.gtk.Label;
import org.gnome.gtk.Orientation;
import org.gnome.gtk.Revealer;
import org.gnome.gtk.RevealerTransitionType;
import org.gnome.gtk.Separator;
import org.gnome.gtk.Stack;
import org.gnome.gtk.StackTransitionType;
import org.gnome.gtk.Widget;
import org.gnome.gtk.Window;
import org.gnome.pango.EllipsizeMode;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Consumer;

final class ChatSidebar {
    record Row(String peerId,String label,String detail,long unread,boolean pinned,long timestamp,
               boolean connected,byte[] avatar) {
        Row(String peerId,String label,String detail){this(peerId,label,detail,0,false,0,false,null);}

        @Override public boolean equals(Object other){
            return other instanceof Row value&&Objects.equals(peerId,value.peerId)
                    &&Objects.equals(label,value.label)&&Objects.equals(detail,value.detail)
                    &&unread==value.unread&&pinned==value.pinned&&timestamp==value.timestamp
                    &&connected==value.connected&&Arrays.equals(avatar,value.avatar);
        }

        @Override public int hashCode(){
            return 31*Objects.hash(peerId,label,detail,unread,pinned,timestamp,connected)
                    +Arrays.hashCode(avatar);
        }
    }
    private static CssProvider styles;
    private final Box root=new Box(Orientation.VERTICAL,0);
    private final Stack pages=new Stack(),headers=new Stack(),sections=new Stack();
    private final Button history=new Button();
    private final Map<String,SidebarList> lists=new LinkedHashMap<>();
    private final Label archiveUnread=new Label("");
    private final Revealer archiveUnreadReveal=new Revealer();
    private final Button back=new Button();
    private final Revealer paginationReveal=new Revealer();
    private final Label self=new Label("");
    private final Label connection=new Label("");
    private final Label page=new Label("");
    private final AvatarView selfPicture=new AvatarView(44);
    private final Box pagination=new Box(Orientation.HORIZONTAL,6);
    private String currentMode="";
    private boolean actionsEnabled=true;
    final Entry search=new Entry();
    final Button previous=new Button(),next=new Button();
    final Button chats=new Button(),contacts=new Button(),archive=new Button(),addContact=new Button();

    Box widget(){return root;}

    void build(Window window,String profile,Runnable openProfile,Runnable searchHistory,Runnable quit,Runnable backToChats,GlobalSearchPage global) {
        installStyle(window);
        root.addCssClass("spark-chat-sidebar");
        root.setSizeRequest(244,-1);
        Box top=new Box(Orientation.VERTICAL,10);
        top.setMarginStart(12);top.setMarginEnd(12);top.setMarginBottom(8);
        Box normal=new Box(Orientation.VERTICAL,0);normal.setVexpand(true);
        Box header=new Box(Orientation.HORIZONTAL,6);
        Label brand=new Label("SPARK");
        brand.addCssClass("title-1");
        brand.setHalign(Align.START);brand.setHexpand(true);
        header.append(brand);
        iconButton(addContact,SparkIcons.Kind.PLUS,"Add contact");
        header.append(addContact);
        iconButton(history,SparkIcons.Kind.SEARCH,"Global search");
        history.onClicked(searchHistory::run);header.append(history);
        headers.setHhomogeneous(true);
        headers.addNamed(header,"normal");
        headers.addNamed(global.header(),"search");
        headers.setVisibleChildName("normal");
        headers.setMarginStart(12);headers.setMarginEnd(12);headers.setMarginTop(12);headers.setMarginBottom(8);
        root.append(headers);
        Box modes=new Box(Orientation.HORIZONTAL,4);
        modes.setHomogeneous(true);
        modeButton(chats,"Chats");modeButton(contacts,"Contacts");
        modes.append(chats);modes.append(contacts);top.append(modes);
        search.setPlaceholderText("Search contacts");search.setMaxLength(256);
        search.setWidthChars(8);search.setMaxWidthChars(18);
        search.setMarginStart(4);search.setMarginEnd(4);
        normal.append(top);

        pages.setVexpand(true);pages.setHexpand(true);
        for(String mode:List.of("CHATS","ARCHIVE","CONTACTS")){
            SidebarList list=new SidebarList(mode);
            lists.put(mode,list);pages.addNamed(list.widget(),mode);
        }
        Objects.requireNonNull(lists.get("CONTACTS")).prepend(search);
        Box archiveRow=new Box(Orientation.HORIZONTAL,10);
        archiveRow.append(SparkIcons.create(SparkIcons.Kind.ARCHIVE));
        Label archiveTitle=new Label("Archived chats");
        archiveTitle.setHalign(Align.START);archiveTitle.setHexpand(true);
        archiveRow.append(archiveTitle);
        archiveUnread.addCssClass("spark-unread");
        archiveUnreadReveal.setChild(archiveUnread);
        archiveUnreadReveal.setTransitionType(RevealerTransitionType.SLIDE_LEFT);
        archiveRow.append(archiveUnreadReveal);
        archive.setChild(archiveRow);archive.addCssClass("spark-sidebar-archive");
        UiUpdates.tooltip(archive,"Open archived chats");
        Objects.requireNonNull(lists.get("CHATS")).prepend(archive);
        Box backRow=new Box(Orientation.HORIZONTAL,10);
        backRow.append(SparkIcons.create(SparkIcons.Kind.LEFT));
        Label backTitle=new Label("Archived chats");
        backTitle.setHexpand(true);backTitle.setHalign(Align.START);backRow.append(backTitle);
        back.setChild(backRow);back.addCssClass("spark-sidebar-archive");
        UiUpdates.tooltip(back,"Back to chats");back.onClicked(backToChats::run);
        Objects.requireNonNull(lists.get("ARCHIVE")).prepend(back);
        normal.append(pages);
        pages.setVisibleChildName("CHATS");

        inset(pagination,8);
        iconButton(previous,SparkIcons.Kind.LEFT,"Previous page");
        iconButton(next,SparkIcons.Kind.RIGHT,"Next page");
        page.setHexpand(true);
        pagination.append(previous);pagination.append(page);pagination.append(next);
        reveal(paginationReveal,pagination);normal.append(paginationReveal);

        normal.append(new Separator(Orientation.HORIZONTAL));
        Box footer=new Box(Orientation.VERTICAL,8);inset(footer,10);
        Box line=new Box(Orientation.HORIZONTAL,6);
        Button profileButton=new Button();profileButton.addCssClass("spark-sidebar-action");
        profileButton.setHexpand(true);profileButton.setTooltipText("My profile");
        Box profileRow=new Box(Orientation.HORIZONTAL,8);
        profileRow.append(selfPicture.widget());
        Box labels=new Box(Orientation.VERTICAL,3);labels.setHexpand(true);
        compact(self);self.addCssClass("heading");labels.append(self);
        compact(connection);connection.addCssClass("dim-label");labels.append(connection);
        profileRow.append(labels);profileButton.setChild(profileRow);
        profileButton.onClicked(openProfile::run);line.append(profileButton);
        Button quitButton=new Button();iconButton(quitButton,SparkIcons.Kind.LOGOUT,"Quit SPARK");
        quitButton.onClicked(quit::run);line.append(quitButton);
        footer.append(line);normal.append(footer);
        sections.setVexpand(true);sections.setHexpand(true);
        sections.addNamed(normal,"normal");sections.addNamed(global.widget(),"search");
        sections.setVisibleChildName("normal");root.append(sections);
        profile(profile,null);
    }

    void showSearch(boolean open){
        String name=open?"search":"normal";
        if(name.equals(sections.getVisibleChildName()))return;
        headers.setVisibleChildFull(name,StackTransitionType.CROSSFADE);
        GtkMotion.slide(sections,name,open);
        if(!open)history.grabFocus();
    }

    private static void reveal(Revealer revealer,Widget child){
        revealer.setChild(child);
        revealer.setTransitionType(RevealerTransitionType.SLIDE_DOWN);
    }

    private static void inset(Box box,int value){
        box.setMarginStart(value);box.setMarginEnd(value);box.setMarginTop(value);box.setMarginBottom(value);
    }

    private static void compact(Label label){
        label.setHalign(Align.START);label.setEllipsize(EllipsizeMode.END);
        label.setWidthChars(1);
    }

    private static void iconButton(Button button,SparkIcons.Kind kind,String tooltip){
        button.setChild(SparkIcons.create(kind));button.setTooltipText(tooltip);
        button.addCssClass("spark-sidebar-action");button.setValign(Align.CENTER);
    }

    private static void modeButton(Button button,String title){
        button.setLabel(title);button.addCssClass("spark-sidebar-mode");
    }

    void mode(String mode,boolean changed){
        currentMode=mode;
        selectedClass(chats,"CHATS".equals(mode)||"ARCHIVE".equals(mode));
        selectedClass(contacts,"CONTACTS".equals(mode));
        if(changed){
            for(SidebarList list:lists.values())list.setActionsEnabled(false);
            UiUpdates.reveal(paginationReveal,false);
        }
        setActionsEnabled(actionsEnabled,mode);
    }

    void setActionsEnabled(boolean enabled,String mode){
        actionsEnabled=enabled;
        UiUpdates.sensitive(addContact,enabled);
        UiUpdates.sensitive(chats,enabled);UiUpdates.sensitive(contacts,enabled);
        UiUpdates.sensitive(archive,enabled&&"CHATS".equals(mode));UiUpdates.sensitive(back,enabled&&"ARCHIVE".equals(mode));
        for(var item:lists.entrySet())item.getValue().setActionsEnabled(enabled&&item.getKey().equals(mode));
    }

    void archiveUnread(long unread){
        if(unread>0)UiUpdates.text(archiveUnread,unread>999?"999+":Long.toString(unread));
        UiUpdates.reveal(archiveUnreadReveal,unread>0);
    }

    void profile(String name,byte[] avatar){
        UiUpdates.text(self,name==null||name.isBlank()?"Local profile":name);
        selfPicture.setImage(avatar);
    }

    void connection(int count,int port){
        UiUpdates.text(connection,count==0?"No direct peers":count+" connected");
        UiUpdates.tooltip(connection,count+" directly connected peers · TCP "+port);
    }

    void pagination(int offset,int size,boolean more){
        UiUpdates.text(page,Integer.toString(offset/size+1));
        UiUpdates.sensitive(previous,offset>0);UiUpdates.sensitive(next,more);
        UiUpdates.reveal(paginationReveal,offset>0||more);
    }

    void select(String peer){
        for(SidebarList list:lists.values())list.select(peer);
    }

    void render(List<Row> data,String mode,String selected,Consumer<Row> action){
        if(!mode.equals(currentMode))return;
        SidebarList list=Objects.requireNonNull(lists.get(mode));
        list.render(data,selected,action,actionsEnabled);
        String previous=pages.getVisibleChildName();
        if(!mode.equals(previous)){
            List<String> order=List.of("CHATS","ARCHIVE","CONTACTS");
            GtkMotion.slide(pages,mode,order.indexOf(mode)>order.indexOf(previous));
        }
    }

    void updateConnections(Map<String,ConnectionRoute> states){
        SidebarList list=lists.get(currentMode);
        if(list!=null)list.updateConnections(states);
    }

    void updateTyping(Set<String> peers){
        for(SidebarList list:lists.values())list.updateTyping(peers);
    }

    private static void selectedClass(Button button,boolean selected){
        UiUpdates.css(button,"spark-selected",selected);
    }

    private static void installStyle(Window window){
        if(styles!=null)return;
        styles=new CssProvider();
        styles.loadFromString("""
                .spark-chat-sidebar { background-color: alpha(currentColor, 0.045); }
                .spark-chat-sidebar .spark-sidebar-mode,
                .spark-chat-sidebar .spark-sidebar-action,
                .spark-chat-sidebar .spark-sidebar-archive,
                .spark-chat-sidebar .spark-sidebar-row {
                    border: none; box-shadow: none; background-image: none;
                    background-color: transparent; border-radius: 9px;
                    transition: background-color 160ms ease-out, color 160ms ease-out;
                }
                .spark-chat-sidebar .spark-sidebar-row { padding: 9px 10px; min-height: 48px; }
                .spark-chat-sidebar .spark-sidebar-archive { padding: 8px 10px; min-height: 24px; }
                .spark-chat-sidebar .spark-sidebar-mode { padding: 7px 4px; }
                .spark-chat-sidebar .spark-sidebar-action { padding: 6px; }
                .spark-chat-sidebar .spark-sidebar-mode:hover,
                .spark-chat-sidebar .spark-sidebar-action:hover,
                .spark-chat-sidebar .spark-sidebar-archive:hover,
                .spark-chat-sidebar .spark-sidebar-row:hover { background-color: alpha(currentColor, 0.075); }
                .spark-chat-sidebar .spark-sidebar-action:active,
                .spark-chat-sidebar .spark-sidebar-row:active,
                .spark-chat-sidebar .spark-sidebar-archive:active { background-color: alpha(currentColor, 0.19); }
                .spark-chat-sidebar .spark-selected { background-color: alpha(currentColor, 0.15); }
                .spark-chat-sidebar .spark-unread {
                    background-color: #4879c5; color: white; border-radius: 10px;
                    padding: 2px 7px; font-size: 0.86em; font-weight: bold;
                }
                .spark-chat-sidebar .spark-connection-dot {
                    background-color: currentColor;
                    border: 2px solid @window_bg_color;
                    border-radius: 999px;
                    min-width: 9px; min-height: 9px;
                    padding: 0; margin: 0;
                }
                .spark-chat-sidebar entry { border-radius: 8px; padding: 5px 8px; }
                """);
        Gtk.styleContextAddProviderForDisplay(window.getDisplay(),styles,600);
    }
}
