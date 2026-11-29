package io.github.q7nm.spark.gui.widgets;

import org.gnome.gtk.*;
import static io.github.q7nm.spark.gui.widgets.GtkWidgets.label;

public final class FormFields {
    private static CssProvider styles;
    private FormFields(){}

    public static void install(Window window){
        if(styles!=null)return;
        styles=new CssProvider();
        styles.loadFromString("""
                .spark-dialog button, .spark-form-card button, .spark-dialog passwordentry,
                .spark-form-card passwordentry, .spark-form-card dropdown {
                    border-radius: 9px;
                    transition: background-color 160ms ease-out, border-color 160ms ease-out, box-shadow 160ms ease-out;
                }
                .spark-dialog button.suggested-action {
                    background-image: none; background-color: #4879c5; color: white;
                }
                .spark-dialog button.suggested-action:hover { background-color: #398de5; }
                .spark-dialog button.suggested-action:disabled { opacity: 0.6; }
                .spark-dialog button.flat, .spark-dialog button.spark-list-action {
                    background-image: none; background-color: transparent; box-shadow: none; border: none;
                }
                .spark-dialog button.flat:hover, .spark-dialog button.spark-list-action:hover {
                    background-color: alpha(currentColor,0.075);
                }
                .spark-dialog button.spark-list-action { padding: 10px 12px; }
                .spark-form-card passwordentry { min-height: 28px; padding: 4px 8px; }
                .spark-form-card {
                    background-color: alpha(currentColor, 0.055);
                    border: 1px solid alpha(currentColor, 0.10);
                    border-radius: 12px;
                    padding: 0;
                }
                entry.spark-form-entry {
                    border-radius: 8px;
                    min-height: 28px;
                    padding: 4px 8px;
                    transition: background-color 160ms ease-out, border-color 160ms ease-out, box-shadow 160ms ease-out;
                }
                .spark-form-text {
                    background-color: alpha(currentColor, 0.035);
                    border: 1px solid alpha(currentColor, 0.16);
                    border-radius: 8px;
                    transition: border-color 160ms ease-out;
                }
                .spark-form-text:focus-within { border-color: alpha(currentColor, 0.48); }
                .spark-form-text textview, .spark-form-text textview text { background-color: transparent; }
                .spark-contact-scroll scrollbar.vertical {
                    background-color: transparent;
                    border: none;
                    box-shadow: none;
                    min-width: 8px;
                }
                .spark-contact-scroll scrollbar.vertical trough {
                    background-color: transparent;
                    border: none;
                    min-width: 8px;
                }
                .spark-contact-scroll scrollbar.vertical slider {
                    background-color: alpha(currentColor, 0.27);
                    border: 2px solid transparent;
                    background-clip: padding-box;
                    border-radius: 6px;
                    min-width: 5px;
                    min-height: 28px;
                    transition: background-color 160ms ease-out;
                }
                .spark-contact-scroll scrollbar.vertical slider:hover {
                    background-color: alpha(currentColor, 0.45);
                }
                .spark-form-card separator {
                    background-color: alpha(currentColor, 0.09);
                    min-height: 1px;
                }
                """);
        Gtk.styleContextAddProviderForDisplay(window.getDisplay(),styles,600);
    }

    public static Box card(){
        Box card=new Box(Orientation.VERTICAL,0);
        card.addCssClass("spark-form-card");
        card.setHexpand(true);card.setHalign(Align.FILL);
        return card;
    }

    public static void append(Box card,Widget widget){
        Separator separator=new Separator(Orientation.HORIZONTAL);
        boolean hasPrevious=card.getFirstChild()!=null;
        if(hasPrevious)card.append(separator);
        Box row=new Box(Orientation.VERTICAL,4);
        row.setMarginStart(16);row.setMarginEnd(16);row.setMarginTop(12);row.setMarginBottom(12);
        row.append(widget);card.append(row);
        Runnable visibility=()->{
            row.setVisible(widget.getVisible());
            if(hasPrevious)separator.setVisible(widget.getVisible());
        };
        widget.onNotify("visible",ignored->visibility.run());
        visibility.run();
    }

    public static Entry input(String value,String placeholder,int max){
        Entry field=new Entry();
        field.addCssClass("spark-form-entry");
        field.setMaxLength(max);field.setText(value==null?"":value);
        if(placeholder!=null)field.setPlaceholderText(placeholder);
        field.setWidthChars(10);field.setMaxWidthChars(18);
        field.setHexpand(true);field.setHalign(Align.FILL);
        return field;
    }

    public static TextView multiline(Box card,String title,String value,int height,Widget accessory){
        Box contents=new Box(Orientation.VERTICAL,5);
        Box heading=new Box(Orientation.HORIZONTAL,8);
        Label caption=label(title);caption.addCssClass("dim-label");caption.setHexpand(true);
        heading.append(caption);heading.append(accessory);
        TextView field=new TextView();
        field.setWrapMode(WrapMode.WORD_CHAR);
        field.setLeftMargin(8);field.setRightMargin(8);field.setTopMargin(8);field.setBottomMargin(8);
        field.getBuffer().setText(value==null?"":value,-1);
        ScrolledWindow scroll=new ScrolledWindow();
        scroll.setPolicy(PolicyType.NEVER,PolicyType.AUTOMATIC);scroll.setOverlayScrolling(false);
        scroll.setPropagateNaturalHeight(false);
        scroll.setSizeRequest(-1,height);scroll.addCssClass("spark-form-text");
        scroll.setChild(field);contents.append(heading);contents.append(scroll);
        append(card,contents);return field;
    }

    public static Entry entry(Box card,String title,String value,String placeholder,int max){
        Box contents=new Box(Orientation.VERTICAL,5);
        Label caption=label(title);caption.addCssClass("dim-label");
        Entry field=input(value,placeholder,max);
        contents.append(caption);contents.append(field);
        append(card,contents);
        return field;
    }
}
