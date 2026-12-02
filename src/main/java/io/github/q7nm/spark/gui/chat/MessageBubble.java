package io.github.q7nm.spark.gui.chat;

import io.github.q7nm.spark.messaging.model.ConversationMessage;
import io.github.q7nm.spark.gui.widgets.UiUpdates;
import io.github.q7nm.spark.gui.widgets.GtkMotion;
import io.github.q7nm.spark.gui.widgets.SparkIcons;
import static io.github.q7nm.spark.gui.widgets.SparkIcons.Kind.*;
import org.gnome.graphene.Rect;
import org.gnome.gtk.*;
import org.gnome.pango.EllipsizeMode;
import java.time.*;
import java.time.format.DateTimeFormatter;
import java.util.Objects;
import static io.github.q7nm.spark.gui.widgets.GtkWidgets.label;

final class MessageBubble {
    private static final DateTimeFormatter TIME=DateTimeFormatter.ofPattern("HH:mm");
    private static final DateTimeFormatter DATE=DateTimeFormatter.ofPattern("dd MMM yyyy");
    final Box row=new Box(Orientation.VERTICAL,5);
    final Box bubble=new Box(Orientation.VERTICAL,4);
    private final Label date=new Label(""),quote=new Label("");
    private final Label unreadDivider=new Label("Unread messages");
    private final Revealer unreadReveal=new Revealer();
    private final ConversationMessage message;
    private Label selectableText;
    final MessageMenu menu;

    MessageBubble(ConversationMessage message,AttachmentWidgets attachment,ChatHistory.Actions actions){
        this.message=message;
        row.setHexpand(true);
        date.addCssClass("spark-chat-date");date.setHalign(Align.CENTER);date.setVisible(false);
        row.append(date);
        unreadDivider.addCssClass("spark-unread-divider");
        unreadDivider.setHalign(Align.FILL);
        unreadReveal.setChild(unreadDivider);
        unreadReveal.setTransitionType(RevealerTransitionType.SLIDE_DOWN);
        unreadReveal.setTransitionDuration(GtkMotion.SHORT);
        row.append(unreadReveal);
        bubble.addCssClass("spark-message");
        bubble.addCssClass(message.outgoing()?"spark-outgoing":"spark-incoming");
        bubble.setHalign(message.outgoing()?Align.END:Align.START);
        bubble.setMarginStart(message.outgoing()?42:0);
        bubble.setMarginEnd(message.outgoing()?0:42);
        if(message.forwarded()){
            Label forwarded=label("Forwarded message");
            forwarded.addCssClass("accent");forwarded.addCssClass("caption");bubble.append(forwarded);
        }
        if(message.replyToMessageId()!=null){
            quote.addCssClass("spark-message-quote");
            quote.setHalign(Align.FILL);quote.setXalign(0);
            quote.setEllipsize(EllipsizeMode.END);
            quote.setMaxWidthChars(45);
            Button reference=new Button();
            reference.setChild(quote);reference.addCssClass("spark-chat-action");
            reference.setFocusOnClick(false);reference.setTooltipText("Go to original message");
            reference.onClicked(()->{if(actions.available(message))actions.jumpToReply(message);});
            bubble.append(reference);
        }
        if(attachment!=null)bubble.append(attachment.info);
        if(message.text()!=null&&!message.text().isEmpty()){
            Label text=label(message.text());
            text.setMaxWidthChars(52);text.setSelectable(true);text.setXalign(0);
            text.addCssClass("spark-message-text");
            selectableText=text;
            bubble.append(text);
        }
        Box meta=new Box(Orientation.HORIZONTAL,5);meta.setHalign(Align.END);
        Label time=new Label((message.edited()?"edited · ":"")+TIME.format(at(message)));
        time.addCssClass("dim-label");time.addCssClass("spark-message-meta");meta.append(time);
        if(message.outgoing()){
            String status=message.status();
            SparkIcons.Kind kind=switch(status){
                case "QUEUED" -> CLOCK;
                case "SENT" -> SENT;
                case "DELIVERED" -> DELIVERED;
                case "READ" -> READ;
                case "EXPIRED" -> DELIVERY_ERROR;
                default -> null;
            };
            Widget mark=kind==null?new Label("·"):SparkIcons.create(kind,14);
            mark.setValign(Align.CENTER);
            mark.setTooltipText(switch(status){
                case "QUEUED" -> "Waiting to send";
                case "SENT" -> "Sent, awaiting delivery";
                case "DELIVERED" -> "Delivered";
                case "READ" -> "Read";
                case "EXPIRED" -> "Delivery expired";
                default -> status;
            });
            meta.append(mark);
        }
        bubble.append(meta);
        Box line=new Box(Orientation.VERTICAL,0);
        line.setHexpand(true);line.setHalign(Align.FILL);line.setCanTarget(true);
        line.append(bubble);row.append(line);
        GestureClick replyGesture=new GestureClick();
        replyGesture.setButton(1);
        replyGesture.setPropagationPhase(PropagationPhase.CAPTURE);
        replyGesture.onPressed((count,x,y)->{
            if(count!=2||!actions.available(message)||overButton(line,line,x,y))return;
            replyGesture.setState(EventSequenceState.CLAIMED);
            clearSelection();
            actions.reply(message);
        });
        line.addController(replyGesture);
        menu=new MessageMenu(line,bubble,()->actions.available(message),items->{
            items.add(REPLY,"Reply",()->actions.reply(message));
            if(message.text()!=null&&!message.text().isEmpty())
                items.add(COPY,"Copy text",()->bubble.getClipboard().setText(message.text()));
            if(message.outgoing())items.add(EDIT,attachment==null?"Edit":"Edit caption",()->actions.edit(message));
            if(attachment==null){
                items.add(FORWARD,"Forward",()->actions.forward(message));
                if(message.outgoing()&&"EXPIRED".equals(message.status()))items.add(RETRY,"Retry",()->actions.retry(message));
            }else attachment.populateMenu(items);
            items.add(TRASH,"Delete…",()->actions.delete(message));
        });
        if(attachment!=null)attachment.onMenu(menu::open);
    }

    // File cards and quote links retain their normal single-click actions.
    private static boolean overButton(Widget node,Box line,double x,double y){
        if(!node.getVisible()||!node.getMapped())return false;
        if(node instanceof Button){
            try(var arena=java.lang.foreign.Arena.ofConfined()){
                var bounds=new Rect(arena);
                return node.computeBounds(line,bounds)
                        &&x>=bounds.getX()&&y>=bounds.getY()
                        &&x<bounds.getX()+bounds.getWidth()&&y<bounds.getY()+bounds.getHeight();
            }
        }
        for(Widget child=node.getFirstChild();child!=null;child=child.getNextSibling())
            if(overButton(child,line,x,y))return true;
        return false;
    }

    private static ZonedDateTime at(ConversationMessage item){
        return Instant.ofEpochMilli(item.createdAt()).atZone(ZoneId.systemDefault());
    }

    void context(ConversationMessage previous,ConversationMessage original,boolean unreadBoundary){
        UiUpdates.reveal(unreadReveal,unreadBoundary);
        boolean newDay=previous==null||!at(previous).toLocalDate().equals(at(message).toLocalDate());
        if(newDay)UiUpdates.text(date,DATE.format(at(message)));
        UiUpdates.visible(date,newDay);
        boolean grouped=previous!=null&&!unreadBoundary&&!newDay&&previous.outgoing()==message.outgoing()
                &&Objects.equals(previous.sourceId(),message.sourceId())
                &&message.createdAt()>=previous.createdAt()&&message.createdAt()-previous.createdAt()<=120_000;
        UiUpdates.css(bubble,"spark-grouped",grouped);
        int margin=grouped?0:4;
        if(row.getMarginTop()!=margin)row.setMarginTop(margin);
        if(message.replyToMessageId()!=null){
            String preview=original==null?"Original message not loaded":
                    original.attachment()!=null?original.attachment().fileName():Objects.toString(original.text(),"");
            preview=preview.replace('\n',' ').replace('\r',' ');
            if(preview.codePointCount(0,preview.length())>100)
                preview=preview.substring(0,preview.offsetByCodePoints(0,100))+"…";
            UiUpdates.text(quote,original==null?preview:(original.outgoing()?"You: ":"Reply: ")+preview);
        }
    }

    void clearSelection(){
        if(selectableText!=null)selectableText.selectRegion(0,0);
    }

    void highlight(boolean value){UiUpdates.css(bubble,"spark-highlight",value);}
}
