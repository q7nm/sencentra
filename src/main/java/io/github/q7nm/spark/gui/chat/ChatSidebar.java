package io.github.q7nm.spark.gui.chat;

import io.github.q7nm.spark.gui.widgets.GtkMotion;
import io.github.q7nm.spark.gui.widgets.SparkIcons;
import org.gnome.gdk.Texture;
import org.gnome.gtk.*;
import org.gnome.pango.EllipsizeMode;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Objects;
import java.util.function.Consumer;

final class ChatSidebar {
    record Row(String peerId,String label,String detail,long unread,boolean pinned,long timestamp,
               boolean connected,byte[] avatar) {
        Row(String peerId,String label,String detail){this(peerId,label,detail,0,false,0,false,null);}
    }
    private static CssProvider styles;
    private static final DateTimeFormatter CLOCK=DateTimeFormatter.ofPattern("HH:mm");
    private static final DateTimeFormatter DAY=DateTimeFormatter.ofPattern("MMM d");
    private static final DateTimeFormatter YEAR=DateTimeFormatter.ofPattern("yyyy-MM-dd");
    private final Box root=new Box(Orientation.VERTICAL,0);
    private final Box rows=new Box(Orientation.VERTICAL,4);
    private final Label empty=new Label("Loading…");
    private final Label self=new Label("");
    private final Label connection=new Label("");
    private final Label page=new Label("");
    private final Picture selfPicture=new Picture();
    private final Box pagination=new Box(Orientation.HORIZONTAL,6);
    private final LinkedHashMap<String,RowView> views=new LinkedHashMap<>();
    private byte[] selfAvatar;
    private String currentMode="";
    private boolean actionsEnabled=true;
    final Entry search=new Entry();
    final Button previous=new Button(),next=new Button();
    final Button chats=new Button(),contacts=new Button(),archive=new Button(),addContact=new Button();
    final Box manualContact=new Box(Orientation.VERTICAL,6);
    final Entry contactId=new Entry(),contactName=new Entry(),contactHost=new Entry(),contactPort=new Entry();
    final Button saveContact=Button.withLabel("Save contact");

    Box widget(){return root;}

    void build(Window window,String profile,Runnable openProfile,Runnable searchHistory,Runnable settings,Runnable quit) {
        installStyle(window);
        root.addCssClass("spark-chat-sidebar");
        root.setSizeRequest(244,-1);
        Box top=new Box(Orientation.VERTICAL,10);
        inset(top,12);
        Box header=new Box(Orientation.HORIZONTAL,6);
        Label brand=new Label("SPARK");
        brand.addCssClass("title-1");
        brand.setHalign(Align.START);brand.setHexpand(true);
        header.append(brand);
        iconButton(addContact,SparkIcons.Kind.PLUS,"Add contact");
        header.append(addContact);
        Button history=new Button();
        iconButton(history,SparkIcons.Kind.SEARCH,"Search message history");
        history.onClicked(searchHistory::run);header.append(history);
        top.append(header);
        Box modes=new Box(Orientation.HORIZONTAL,4);
        modes.setHomogeneous(true);
        modeButton(chats,"Chats");modeButton(contacts,"Contacts");modeButton(archive,"Archive");
        modes.append(chats);modes.append(contacts);modes.append(archive);top.append(modes);
        search.setPlaceholderText("Search contacts");search.setMaxLength(256);
        search.setWidthChars(8);search.setMaxWidthChars(18);search.setVisible(false);
        top.append(search);
        root.append(top);

        Box listing=new Box(Orientation.VERTICAL,6);
        listing.setMarginStart(8);listing.setMarginEnd(8);
        empty.addCssClass("dim-label");empty.setWrap(true);
        empty.setMarginTop(32);empty.setMarginBottom(24);
        listing.append(empty);listing.append(rows);
        ScrolledWindow scroll=new ScrolledWindow();
        scroll.setPolicy(PolicyType.NEVER,PolicyType.AUTOMATIC);
        scroll.setOverlayScrolling(false);scroll.setVexpand(true);scroll.setHexpand(true);
        scroll.setChild(listing);root.append(scroll);

        inset(manualContact,12);manualContact.addCssClass("spark-sidebar-manual");
        Label manualTitle=new Label("Add by Node ID");
        manualTitle.addCssClass("heading");manualTitle.setHalign(Align.START);
        manualContact.append(manualTitle);
        field(contactId,"Node ID (64 hex characters)",64);
        field(contactName,"Local nickname (optional)",64);
        field(contactHost,"IP or hostname (optional)",255);
        field(contactPort,"Peer TCP port (optional)",5);
        saveContact.addCssClass("suggested-action");
        manualContact.append(saveContact);manualContact.setVisible(false);root.append(manualContact);
        inset(pagination,8);
        iconButton(previous,SparkIcons.Kind.LEFT,"Previous page");
        iconButton(next,SparkIcons.Kind.RIGHT,"Next page");
        page.setHexpand(true);
        pagination.append(previous);pagination.append(page);pagination.append(next);
        pagination.setVisible(false);root.append(pagination);

        root.append(new Separator(Orientation.HORIZONTAL));
        Box footer=new Box(Orientation.VERTICAL,8);inset(footer,10);
        Box line=new Box(Orientation.HORIZONTAL,6);
        Button profileButton=new Button();profileButton.addCssClass("spark-sidebar-action");
        profileButton.setHexpand(true);profileButton.setTooltipText("My profile");
        Box profileRow=new Box(Orientation.HORIZONTAL,8);
        selfPicture.setSizeRequest(44,44);selfPicture.setHalign(Align.CENTER);selfPicture.setValign(Align.CENTER);
        profileRow.append(selfPicture);
        Box labels=new Box(Orientation.VERTICAL,3);labels.setHexpand(true);
        compact(self);self.addCssClass("heading");labels.append(self);
        compact(connection);connection.addCssClass("dim-label");labels.append(connection);
        profileRow.append(labels);profileButton.setChild(profileRow);
        profileButton.onClicked(openProfile::run);line.append(profileButton);
        Button settingsButton=new Button();iconButton(settingsButton,SparkIcons.Kind.SETTINGS,"Settings");
        settingsButton.onClicked(settings::run);line.append(settingsButton);
        Button quitButton=new Button();iconButton(quitButton,SparkIcons.Kind.LOGOUT,"Quit SPARK");
        quitButton.onClicked(quit::run);line.append(quitButton);
        footer.append(line);root.append(footer);
        profile(profile,null);
    }

    private void field(Entry entry,String placeholder,int length){
        entry.setPlaceholderText(placeholder);entry.setMaxLength(length);
        entry.setWidthChars(8);entry.setMaxWidthChars(18);manualContact.append(entry);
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
        selectedClass(chats,"CHATS".equals(mode));
        selectedClass(contacts,"CONTACTS".equals(mode));
        selectedClass(archive,"ARCHIVE".equals(mode));
        selectedClass(addContact,"DISCOVERED".equals(mode));
        search.setVisible("CONTACTS".equals(mode)||"DISCOVERED".equals(mode));
        search.setPlaceholderText("DISCOVERED".equals(mode)?"Search discovered nodes":"Search contacts");
        manualContact.setVisible("DISCOVERED".equals(mode));
        if(changed){
            for(RowView view:views.values())rows.remove(view.button);
            views.clear();empty.setText("Loading…");empty.setVisible(true);pagination.setVisible(false);
        }
        setActionsEnabled(actionsEnabled,mode);
    }

    void setActionsEnabled(boolean enabled,String mode){
        actionsEnabled=enabled;
        addContact.setSensitive(enabled&&!"DISCOVERED".equals(mode));
        saveContact.setSensitive(enabled);
        chats.setSensitive(enabled);contacts.setSensitive(enabled);archive.setSensitive(enabled);
        for(RowView view:views.values())view.button.setSensitive(enabled);
    }

    void profile(String name,byte[] avatar){
        self.setText(name==null||name.isBlank()?"Local profile":name);
        if(selfAvatar!=avatar){selfAvatar=avatar;picture(selfPicture,avatar);}
    }

    void connection(int count,int port){
        connection.setText(count==0?"No direct peers":count+" connected");
        connection.setTooltipText(count+" directly connected peers · TCP "+port);
    }

    void pagination(int offset,int size,boolean more){
        page.setText(Integer.toString(offset/size+1));
        previous.setSensitive(offset>0);next.setSensitive(more);
        pagination.setVisible(offset>0||more);
    }

    void select(String peer){
        for(var entry:views.entrySet())selectedClass(entry.getValue().button,Objects.equals(peer,entry.getKey()));
    }

    void render(List<Row> data,String mode,String selected,Consumer<Row> action){
        if(!mode.equals(currentMode))return;
        var ids=new java.util.HashSet<String>();
        for(Row row:data)ids.add(row.peerId());
        var iterator=views.entrySet().iterator();
        while(iterator.hasNext()){
            var item=iterator.next();
            if(!ids.contains(item.getKey())){rows.remove(item.getValue().button);iterator.remove();}
        }
        Button previousRow=null;
        for(Row row:data){
            RowView view=views.get(row.peerId());
            if(view==null){
                view=new RowView();
                views.put(row.peerId(),view);
                rows.insertChildAfter(view.button,previousRow);
            }
            view.update(row,action,mode);
            view.button.setSensitive(actionsEnabled);
            selectedClass(view.button,Objects.equals(selected,row.peerId()));
            if(!Objects.equals(view.button.getPrevSibling(),previousRow))rows.reorderChildAfter(view.button,previousRow);
            previousRow=view.button;
        }
        empty.setText(switch(mode){
            case "DISCOVERED"->"No discovered nodes. Add a contact by Node ID below.";
            case "CONTACTS"->"No matching contacts";
            case "ARCHIVE"->"No archived conversations";
            default->"No conversations yet";
        });
        boolean wasEmpty=empty.getVisible();
        empty.setVisible(data.isEmpty());
        if(wasEmpty&&!data.isEmpty())GtkMotion.fadeIn(rows,180);
    }

    private static void selectedClass(Button button,boolean selected){
        if(selected)button.addCssClass("spark-selected");else button.removeCssClass("spark-selected");
    }

    private static void picture(Picture picture,byte[] png){
        try{picture.setPaintable(png==null?null:Texture.fromBytes(png));}
        catch(Exception error){picture.setPaintable(null);}
    }

    private static String time(long millis){
        if(millis<=0)return "";
        var date=Instant.ofEpochMilli(millis).atZone(ZoneId.systemDefault());
        LocalDate today=LocalDate.now();
        return date.toLocalDate().equals(today)?CLOCK.format(date):
                date.getYear()==today.getYear()?DAY.format(date):YEAR.format(date);
    }

    private static final class RowView {
        final Button button=new Button();
        final Picture avatar=new Picture();
        final Label title=new Label(""),detail=new Label(""),timestamp=new Label(""),unread=new Label("");
        final Image pin=SparkIcons.create(SparkIcons.Kind.PIN);
        final Image plus=SparkIcons.create(SparkIcons.Kind.PLUS);
        private Row row;
        private Consumer<Row> action;
        private byte[] currentAvatar;
        RowView(){
            button.addCssClass("spark-sidebar-row");button.setHexpand(true);
            Box content=new Box(Orientation.HORIZONTAL,10);
            avatar.setSizeRequest(44,44);avatar.setValign(Align.CENTER);avatar.setHalign(Align.CENTER);
            content.append(avatar);
            Box labels=new Box(Orientation.VERTICAL,5);labels.setHexpand(true);
            Box upper=new Box(Orientation.HORIZONTAL,6);
            compact(title);title.setHexpand(true);title.addCssClass("heading");upper.append(title);
            timestamp.addCssClass("dim-label");timestamp.addCssClass("caption");upper.append(timestamp);
            labels.append(upper);
            Box lower=new Box(Orientation.HORIZONTAL,5);
            compact(detail);detail.setHexpand(true);detail.addCssClass("dim-label");lower.append(detail);
            pin.setVisible(false);lower.append(pin);
            unread.addCssClass("spark-unread");unread.setVisible(false);lower.append(unread);
            plus.setVisible(false);lower.append(plus);
            labels.append(lower);content.append(labels);button.setChild(content);
            button.onClicked(()->{if(row!=null&&action!=null)action.accept(row);});
        }
        void update(Row value,Consumer<Row> handler,String mode){
            row=value;action=handler;
            title.setText(value.label());
            detail.setText(value.detail());
            timestamp.setText(time(value.timestamp()));timestamp.setVisible(value.timestamp()>0);
            pin.setVisible(value.pinned());
            unread.setText(value.unread()>999?"999+":Long.toString(value.unread()));
            unread.setVisible(value.unread()>0);
            plus.setVisible("DISCOVERED".equals(mode));
            if(value.connected())detail.addCssClass("spark-connected");else detail.removeCssClass("spark-connected");
            button.setTooltipText(value.label()+"\n"+value.peerId());
            if(currentAvatar!=value.avatar()){currentAvatar=value.avatar();picture(avatar,currentAvatar);}
        }
    }

    private static void installStyle(Window window){
        if(styles!=null)return;
        styles=new CssProvider();
        styles.loadFromString("""
                .spark-chat-sidebar { background-color: alpha(currentColor, 0.045); }
                .spark-chat-sidebar .spark-sidebar-mode,
                .spark-chat-sidebar .spark-sidebar-action,
                .spark-chat-sidebar .spark-sidebar-row {
                    border: none; box-shadow: none; background-image: none;
                    background-color: transparent; border-radius: 9px;
                    transition: background-color 160ms ease-out;
                }
                .spark-chat-sidebar .spark-sidebar-row { padding: 9px 10px; min-height: 48px; }
                .spark-chat-sidebar .spark-sidebar-mode { padding: 7px 4px; }
                .spark-chat-sidebar .spark-sidebar-action { padding: 6px; }
                .spark-chat-sidebar .spark-sidebar-mode:hover,
                .spark-chat-sidebar .spark-sidebar-action:hover,
                .spark-chat-sidebar .spark-sidebar-row:hover { background-color: alpha(currentColor, 0.075); }
                .spark-chat-sidebar .spark-selected { background-color: alpha(currentColor, 0.15); }
                .spark-chat-sidebar .spark-unread {
                    background-color: #4879c5; color: white; border-radius: 10px;
                    padding: 2px 7px; font-size: 0.86em; font-weight: bold;
                }
                .spark-chat-sidebar .spark-connected { color: #438d67; }
                .spark-chat-sidebar entry { border-radius: 8px; padding: 5px 8px; }
                """);
        Gtk.styleContextAddProviderForDisplay(window.getDisplay(),styles,600);
    }
}
