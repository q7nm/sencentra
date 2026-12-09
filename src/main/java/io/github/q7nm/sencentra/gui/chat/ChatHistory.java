package io.github.q7nm.sencentra.gui.chat;

import static io.github.q7nm.sencentra.i18n.Translations.tr;

import java.lang.foreign.Arena;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

import org.gnome.adw.CallbackAnimationTarget;
import org.gnome.adw.TimedAnimation;
import org.gnome.gdk.ModifierType;
import org.gnome.glib.GLib;
import org.gnome.graphene.Rect;
import org.gnome.gtk.Align;
import org.gnome.gtk.Box;
import org.gnome.gtk.Button;
import org.gnome.gtk.EventControllerKey;
import org.gnome.gtk.EventControllerLegacy;
import org.gnome.gtk.EventControllerScroll;
import org.gnome.gtk.EventControllerScrollFlags;
import org.gnome.gtk.Label;
import org.gnome.gtk.ListItem;
import org.gnome.gtk.ListScrollFlags;
import org.gnome.gtk.ListView;
import org.gnome.gtk.NoSelection;
import org.gnome.gtk.Orientation;
import org.gnome.gtk.Overlay;
import org.gnome.gtk.ProgressBar;
import org.gnome.gtk.PropagationPhase;
import org.gnome.gtk.Revealer;
import org.gnome.gtk.RevealerTransitionType;
import org.gnome.gtk.ScrollablePolicy;
import org.gnome.gtk.ScrolledWindow;
import org.gnome.gtk.SignalListItemFactory;
import org.gnome.gtk.Spinner;
import org.gnome.gtk.StringList;
import org.gnome.gtk.StringObject;
import org.gnome.gtk.Widget;
import org.javagi.base.Out;
import org.jspecify.annotations.Nullable;

import io.github.q7nm.sencentra.app.FileOperations;
import io.github.q7nm.sencentra.gui.AttachmentSize;
import io.github.q7nm.sencentra.gui.dialogs.GtkPanels;
import io.github.q7nm.sencentra.gui.widgets.GtkWidgets;
import io.github.q7nm.sencentra.gui.widgets.SencentraIcons;
import io.github.q7nm.sencentra.gui.widgets.UiUpdates;
import io.github.q7nm.sencentra.messaging.model.ConversationMessage;

final class ChatHistory {

    interface Actions extends AttachmentWidgets.Actions {

        void restoreFocus();

        void retry(ConversationMessage message);

        void delete(ConversationMessage message);

        void jumpToReply(ConversationMessage message);
    }

    private final AtomicBoolean closed;
    private final Actions actions;
    private final FileOperations files;
    private final PhotoCache photos;
    private static final String SPACER = "spacer", OPERATIONS = "operations", MESSAGE_PREFIX = "message:";
    private static final int BASE_PADDING = 12;
    private final StringList model = new StringList();
    private final List<String> modelKeys = new ArrayList<>();
    private final ListView messages;
    private final Box spacer = new Box(Orientation.VERTICAL, 0);
    private final Label empty = new Label("");
    private final Map<String, RowBinding> rows = new LinkedHashMap<>();
    private final Map<ListItem, RowBinding> bound = new HashMap<>();
    private @Nullable ListItem spacerOwner, operationsOwner;
    private final Map<String, RowBinding> retiring = new HashMap<>();
    private boolean retirementQueued;
    private Map<String, RowState> states = Map.of();
    private final Set<String> animateIds = new HashSet<>();
    private int topPadding = BASE_PADDING;
    private final Box operationCards = new Box(Orientation.VERTICAL, 4);
    private final Map<String, ProgressBar> operationBars = new LinkedHashMap<>();
    private final ScrolledWindow historyScroll;
    private final Overlay panel = new Overlay();
    private final Button latest = new Button();
    private final Revealer latestReveal = new Revealer();
    private final Revealer loadingReveal = new Revealer();
    private final Spinner loadingSpinner = new Spinner();
    private final TimedAnimation historyFade;
    private long loadingGeneration;
    private boolean loadingHistory;

    private static final int MAX_RESTORE_FRAMES = 60;
    private ScrollRestore pendingRestore;
    private int restoreTick;
    private boolean initialized, historyNavigation, positioningInitialHistory;
    private String forceBottomPeer, jumpMessage;
    private String lastPeer, unreadBoundary;
    private List<ConversationMessage> lastHistory = List.of();
    private Map<String, ConversationMessage> lastReferences = Map.of();

    ChatHistory(AtomicBoolean closed, Actions actions, FileOperations files) {
        this.closed = closed;
        this.actions = actions;
        this.files = files;
        photos = new PhotoCache(files, closed);
        historyScroll = new ScrolledWindow();
        GtkWidgets.configureVerticalScroll(historyScroll);
        historyScroll.setVexpand(true);
        historyScroll.addCssClass("sencentra-chat-history");
        spacer.setSizeRequest(-1, BASE_PADDING);
        spacer.setCanTarget(false);
        var factory = new SignalListItemFactory();
        factory.onBind(object -> {
            if (object instanceof ListItem item)
                bind(item);
        });
        factory.onUnbind(object -> {
            if (object instanceof ListItem item)
                unbind(item);
        });
        factory.onTeardown(object -> {
            if (object instanceof ListItem item)
                unbind(item);
        });
        messages = new ListView(new NoSelection<>(model), factory);
        messages.addCssClass("sencentra-history-list");
        messages.setShowSeparators(false);
        messages.setSingleClickActivate(false);
        messages.setVexpand(true);
        UiUpdates.visible(operationCards, false);
        operationCards.setMarginStart(8);
        operationCards.setMarginEnd(24);
        operationCards.setMarginTop(8);
        historyScroll.setChild(messages);
        var adjustment = historyScroll.getVadjustment();
        adjustment.onNotify("page-size", _ -> {
            if (initialized && !historyNavigation && pendingRestore == null && messages.getMapped()
                    && adjustment.getUpper() > adjustment.getPageSize()
                    && adjustment.getUpper() - adjustment.getPageSize() - adjustment.getValue() > 1)
                restoreScroll(new ScrollRestore(null, 0, false, true, adjustment.getValue()));
        });
        EventControllerKey arrows = new EventControllerKey();
        arrows.setPropagationPhase(PropagationPhase.CAPTURE);
        arrows.onKeyPressed((key, code, modifiers) -> {
            boolean arrow = key == 0xff52 || key == 0xff54;
            boolean page = key == 0xff50 || key == 0xff55 || key == 0xff56 || key == 0xff57;
            if (!arrow && !page)
                return false;
            if (modifiers.contains(ModifierType.SHIFT_MASK) || modifiers.contains(ModifierType.CONTROL_MASK)
                    || modifiers.contains(ModifierType.ALT_MASK) || menuOpen())
                return false;
            userScroll();
            if (!arrow)
                return false;
            var value = historyScroll.getVadjustment();
            double max = Math.max(value.getLower(), value.getUpper() - value.getPageSize());
            value.setValue(Math.max(value.getLower(), Math.min(max, value.getValue() + (key == 0xff52 ? -48 : 48))));
            return true;
        });
        historyScroll.addController(arrows);
        var wheel = new EventControllerScroll(EventControllerScrollFlags.VERTICAL);
        wheel.setPropagationPhase(PropagationPhase.CAPTURE);
        wheel.onScrollBegin(this::userScroll);
        wheel.onScroll((dx, dy) -> {
            if (dy != 0)
                userScroll();
            return false;
        });
        historyScroll.addController(wheel);
        var touch = new EventControllerLegacy();
        touch.setPropagationPhase(PropagationPhase.CAPTURE);
        touch.onEvent(event -> {
            if (event != null)
                switch (event.getEventType()) {
                    case TOUCH_BEGIN, TOUCH_UPDATE -> userScroll();
                    default -> {
                    }
                }
            return false;
        });
        historyScroll.addController(touch);
        var scrollbar = new EventControllerLegacy();
        scrollbar.setPropagationPhase(PropagationPhase.CAPTURE);
        scrollbar.onEvent(event -> {
            if (event != null)
                switch (event.getEventType()) {
                    case BUTTON_PRESS, TOUCH_BEGIN, TOUCH_UPDATE -> userScroll();
                    case MOTION_NOTIFY -> {
                        if (event.getModifierState().contains(ModifierType.BUTTON1_MASK))
                            userScroll();
                    }
                    default -> {
                    }
                }
            return false;
        });
        historyScroll.getVscrollbar().addController(scrollbar);
        messages.onMap(this::startRestore);
        messages.onUnmap(this::stopRestore);
        panel.setVexpand(true);
        panel.setChild(historyScroll);
        empty.addCssClass("dim-label");
        empty.setHalign(Align.CENTER);
        empty.setValign(Align.CENTER);
        empty.setCanTarget(false);
        empty.setVisible(false);
        panel.addOverlay(empty);
        panel.setMeasureOverlay(empty, false);
        loadingReveal.setHalign(Align.CENTER);
        loadingReveal.setValign(Align.CENTER);
        loadingReveal.setCanTarget(false);
        loadingReveal.setTransitionType(RevealerTransitionType.CROSSFADE);
        loadingReveal.setChild(loadingSpinner);
        loadingSpinner.onMap(() -> loadingSpinner.setSpinning(true));
        loadingSpinner.onUnmap(() -> loadingSpinner.setSpinning(false));
        panel.addOverlay(loadingReveal);
        panel.setMeasureOverlay(loadingReveal, false);
        historyFade = new TimedAnimation(historyScroll, 0, 1, loadingReveal.getTransitionDuration(),
                new CallbackAnimationTarget(value -> {
                    historyScroll.setOpacity(value);
                    empty.setOpacity(value);
                }));
        latest.addCssClass("circular");
        latest.setChild(SencentraIcons.create(SencentraIcons.Kind.DOWN));
        latest.setTooltipText(tr("Go to latest message"));
        latestReveal.setHalign(Align.END);
        latestReveal.setValign(Align.END);
        latestReveal.setMarginEnd(24);
        latestReveal.setMarginBottom(18);
        latestReveal.setTransitionType(RevealerTransitionType.CROSSFADE);
        latestReveal.setCanTarget(false);
        latest.setSizeRequest(42, 42);
        latest.setFocusOnClick(false);
        latest.setSensitive(false);
        latestReveal.setChild(latest);
        panel.addOverlay(latestReveal);
        panel.setMeasureOverlay(latestReveal, false);
    }

    Overlay panel() {
        return panel;
    }

    void latestAction(Runnable action) {
        latest.onClicked(action::run);
    }

    boolean nearTop() {
        var value = historyScroll.getVadjustment();
        return historyNavigation && historyScroll.getMapped() && value.getPageSize() > 0
                && value.getValue() - value.getLower() <= 160;
    }

    boolean nearBottom() {
        var value = historyScroll.getVadjustment();
        return historyScroll.getMapped() && value.getPageSize() > 0
                && value.getUpper() - value.getPageSize() - value.getValue() <= 160;
    }

    void updateLatest(boolean selected, boolean newer) {
        var value = historyScroll.getVadjustment();
        boolean show = selected && initialized && !positioningInitialHistory
                && (newer || value.getUpper() - value.getPageSize() - value.getValue() > 100);
        if (latestReveal.getCanTarget() != show)
            latestReveal.setCanTarget(show);
        UiUpdates.sensitive(latest, show);
        UiUpdates.reveal(latestReveal, show);
    }

    ScrolledWindow widget() {
        return historyScroll;
    }

    Widget content() {
        return messages;
    }

    Map<String, Box> messages() {
        Map<String, Box> visible = new LinkedHashMap<>();
        rows.forEach((id, binding) -> {
            if (states.containsKey(id))
                visible.put(id, binding.bubble.bubble);
        });
        return visible;
    }

    boolean scrollPending() {
        return pendingRestore != null;
    }

    boolean ready(String peer) {
        return initialized && Objects.equals(lastPeer, peer);
    }

    void renderOperations(String peer, List<ConversationMessage> history, List<FileOperations.Snapshot> operations) {
        Set<String> transfers = new HashSet<>();
        for (var message : history)
            if (message.attachment() != null)
                transfers.add(message.attachment().transferId());
        var visible = operations.stream().filter(operation -> peer != null && switch (operation.kind()) {
            case OFFER, IMAGE -> peer.equals(operation.target());
            case FORWARD, RETRY, EXPORT, ACCEPT, REJECT, PAUSE, RESUME, CANCEL, REMOVE ->
                transfers.contains(operation.target());
            default -> false;
        }).toList();
        Set<String> ids = new HashSet<>();
        for (var operation : visible)
            ids.add(operation.operationId());
        var iterator = operationBars.entrySet().iterator();
        while (iterator.hasNext()) {
            var entry = iterator.next();
            if (!ids.contains(entry.getKey())) {
                operationCards.remove(entry.getValue());
                iterator.remove();
            }
        }
        for (var operation : visible) {
            ProgressBar bar = operationBars.get(operation.operationId());
            if (bar == null) {
                bar = new ProgressBar();
                bar.setShowText(true);
                operationBars.put(operation.operationId(), bar);
                operationCards.append(bar);
            }
            if (operation.determinate() && operation.totalBytes() > 0)
                bar.setFraction((double) operation.processedBytes() / operation.totalBytes());
            else
                bar.pulse();
            bar.setText(operation.kind() + " · " + operation.phase()
                    + (operation.determinate()
                            ? " · " + AttachmentSize.format(operation.processedBytes()) + " / "
                                    + AttachmentSize.format(operation.totalBytes())
                            : ""));
        }
        UiUpdates.visible(operationCards, !visible.isEmpty());
    }

    void beginLoading() {
        loadingHistory = true;
        long generation = ++loadingGeneration;
        setInitialHistoryPositioning(true);
        GLib.timeoutAdd(GLib.PRIORITY_DEFAULT, 150, () -> {
            if (!closed.get() && loadingGeneration == generation && positioningInitialHistory)
                loadingReveal.setRevealChild(true);
            return false;
        });
    }

    boolean loading() {
        return loadingHistory;
    }

    boolean finishLoading() {
        if (!loadingHistory)
            return false;
        loadingHistory = false;
        if (pendingRestore == null)
            setInitialHistoryPositioning(false);
        return true;
    }

    void reset() {
        loadingGeneration++;
        loadingHistory = false;
        cancelRestore();
        loadingReveal.setRevealChild(false);
        historyFade.reset();
        historyScroll.setOpacity(1);
        empty.setOpacity(1);
        clearPhotos();
        clearMessages();
        var adjustment = historyScroll.getVadjustment();
        adjustment.setValue(adjustment.getLower());
        initialized = false;
        historyNavigation = false;
        lastHistory = List.of();
        lastReferences = Map.of();
        forceBottomPeer = null;
        jumpMessage = null;
        unreadBoundary = null;
        latestReveal.setCanTarget(false);
        UiUpdates.sensitive(latest, false);
        UiUpdates.reveal(latestReveal, false);
        UiUpdates.visible(empty, false);
    }

    boolean followingLatest(String peer) {
        return peer != null && (peer.equals(forceBottomPeer) || ready(peer) && !historyNavigation);
    }

    void followNextRender(String peer) {
        cancelRestore();
        historyNavigation = false;
        forceBottomPeer = peer;
        jumpMessage = null;
    }

    void jumpOnNextRender(String message) {
        cancelRestore();
        historyNavigation = true;
        jumpMessage = message;
        forceBottomPeer = null;
    }

    void updatePhotos() {
        if (closed.get() || !initialized || !historyScroll.getMapped())
            return;
        alignShortHistory();
        if (scrollPending())
            return;
        double height = messages.getHeight();
        if (height <= 0)
            return;
        try (var arena = Arena.ofConfined()) {
            var bounds = new Rect(arena);
            for (RowBinding binding : rows.values()) {
                if (!states.containsKey(binding.id))
                    continue;
                AttachmentWidgets attachment = binding.attachment;
                if (attachment == null || !attachment.photoEligible())
                    continue;
                MessageBubble bubble = binding.bubble;
                boolean visible = bubble.bubble.getMapped() && bubble.bubble.computeBounds(messages, bounds)
                        && bounds.getY() + bounds.getHeight() >= -160 && bounds.getY() <= height + 160;
                attachment.displayPhoto(photos, visible);
            }
        }
    }

    void clearPhotos() {
        photos.clear();
        for (RowBinding binding : rows.values())
            binding.releasePhoto();
    }

    private record RowState(ConversationMessage message, ConversationMessage previous, ConversationMessage original,
            boolean unread, boolean highlighted, boolean last) {
    }

    void render(String peer, List<ConversationMessage> history, Map<String, ConversationMessage> references,
            String highlight, boolean preserve, boolean animateRemovals) {
        boolean force = peer != null && peer.equals(forceBottomPeer);
        boolean newConversation = !initialized || !Objects.equals(lastPeer, peer);
        String firstUnread = history.stream().filter(item -> !item.outgoing() && item.unread())
                .map(message -> Objects.requireNonNull(message).messageId()).findFirst().orElse(null);
        boolean boundaryChanged = !Objects.equals(unreadBoundary, firstUnread);
        boolean animateRemoval = animateRemovals && !newConversation && !force && jumpMessage == null;
        boolean layout = force || newConversation || boundaryChanged || !sameLayout(history, lastHistory)
                || !lastReferences.equals(references) || !animateRemoval && !retiring.isEmpty();
        var adjustment = historyScroll.getVadjustment();
        ScrollRestore prior = newConversation ? null : pendingRestore;
        double position = prior != null ? prior.fallback : adjustment.getValue();
        boolean bottom = force || (!preserve && (newConversation || !historyNavigation
                || (prior != null ? prior.bottom : adjustment.getUpper() - adjustment.getPageSize() - position <= 24)));
        String anchor = null;
        double anchorDelta = 0;
        boolean center = false;
        Set<String> nextIds = new HashSet<>();
        for (var message : history)
            nextIds.add(message.messageId());
        if (layout && !newConversation && !force && prior != null && prior.anchor != null
                && nextIds.contains(prior.anchor)) {
            anchor = prior.anchor;
            anchorDelta = prior.delta;
            center = prior.center;
            bottom = false;
        }
        if (layout && !newConversation && !bottom && anchor == null) {
            try (var arena = Arena.ofConfined()) {
                var bounds = new Rect(arena);
                for (var message : lastHistory) {
                    if (!nextIds.contains(message.messageId()))
                        continue;
                    RowBinding binding = rows.get(message.messageId());
                    if (binding == null || !binding.bubble.bubble.getMapped())
                        continue;
                    if (binding.bubble.bubble.computeBounds(messages, bounds) && bounds.getY() + bounds.getHeight() > 0
                            && bounds.getY() < messages.getHeight()) {
                        anchor = message.messageId();
                        anchorDelta = -bounds.getY();
                        break;
                    }
                }
            }
        }
        if (layout) {
            stopRestore();
            pendingRestore = new ScrollRestore(anchor, anchorDelta, center, bottom, newConversation ? 0.0 : position);
        }
        if (newConversation) {
            setInitialHistoryPositioning(peer != null && !history.isEmpty());
            clearMessages();
        }
        unreadBoundary = firstUnread;
        var byId = new HashMap<String, ConversationMessage>(references);
        for (var message : history)
            byId.put(message.messageId(), message);
        var next = new LinkedHashMap<String, RowState>();
        ConversationMessage previous = null;
        Set<String> eligible = new HashSet<>();
        animateIds.clear();
        for (int i = 0; i < history.size(); i++) {
            var message = history.get(i);
            String id = message.messageId();
            next.put(id, new RowState(message, previous, byId.get(message.replyToMessageId()),
                    id.equals(unreadBoundary), id.equals(highlight), i == history.size() - 1));
            if (!newConversation && !preserve && !states.containsKey(id)
                    && (lastHistory.isEmpty() || message.createdAt() >= lastHistory.getLast().createdAt()))
                animateIds.add(id);
            if (message.attachment() != null && message.attachment().photo()
                    && GtkPanels.previewable(message.attachment()))
                eligible.add(message.attachment().transferId());
            previous = message;
        }
        if (!animateRemoval)
            retiring.clear();
        else {
            retiring.keySet().removeAll(nextIds);
            for (RowBinding binding : rows.values()) {
                if (states.containsKey(binding.id) && !nextIds.contains(binding.id) && binding.widget().getMapped()
                        && binding.widget().getChildRevealed())
                    retiring.put(binding.id, binding);
            }
        }
        states = next;
        photos.retain(eligible);
        lastHistory = List.copyOf(history);
        lastReferences = Map.copyOf(references);
        lastPeer = peer;
        initialized = true;
        UiUpdates.text(empty, peer == null ? tr("Select a conversation") : tr("No messages yet"));
        UiUpdates.visible(empty, history.isEmpty() && retiring.isEmpty());
        if (layout)
            syncModel(displayKeys());
        for (RowBinding binding : List.copyOf(bound.values())) {
            RowState state = states.get(binding.id);
            if (state != null) {
                binding.reveal();
                refreshBinding(binding, state);
            } else if (retiring.get(binding.id) == binding) {
                binding.retire();
                finishRetirement(binding);
            }
        }
        if (layout && rows.size() == modelKeys.size() - 2)
            alignShortHistory();
        if (force)
            forceBottomPeer = null;
        if (jumpMessage != null) {
            String target = jumpMessage;
            jumpMessage = null;
            if (states.containsKey(target)) {
                restoreScroll(new ScrollRestore(target, 0, true, false, position));
                return;
            }
        }
        if (layout && pendingRestore != null)
            restoreScroll(pendingRestore);
    }

    private void bind(ListItem item) {
        item.setActivatable(false);
        item.setSelectable(false);
        item.setFocusable(false);
        if (!(item.getItem() instanceof StringObject value))
            return;
        String key = value.getString();
        if (SPACER.equals(key)) {
            spacerOwner = moveChild(spacerOwner, item, spacer);
            return;
        }
        if (OPERATIONS.equals(key)) {
            operationsOwner = moveChild(operationsOwner, item, operationCards);
            return;
        }
        if (!key.startsWith(MESSAGE_PREFIX))
            return;
        String id = key.substring(MESSAGE_PREFIX.length());
        RowState state = states.get(id);
        if (state == null)
            return;
        RowBinding binding = createBinding(item, state.message());
        if (animateIds.remove(id))
            binding.prepareAppearance();
        bound.put(item, binding);
        rows.put(id, binding);
        item.setChild(binding.widget());
        binding.apply(state);
        binding.reveal();
    }

    private static ListItem moveChild(@Nullable ListItem previous, ListItem item, Widget child) {
        if (previous != null && !previous.equals(item) && Objects.equals(previous.getChild(), child))
            previous.setChild(null);
        if (!Objects.equals(item.getChild(), child))
            item.setChild(child);
        return item;
    }

    private void unbind(ListItem item) {
        if (Objects.equals(spacerOwner, item))
            spacerOwner = null;
        if (Objects.equals(operationsOwner, item))
            operationsOwner = null;
        RowBinding binding = bound.remove(item);
        if (binding != null) {
            rows.remove(binding.id, binding);
            binding.dispose();
            finishRetirement(binding);
        }
        item.setChild(null);
    }

    private RowBinding createBinding(ListItem item, ConversationMessage message) {
        var binding = new RowBinding(item, message, actions, files);
        binding.widget().onNotify("child-revealed", _ -> finishRetirement(binding));
        binding.widget().onUnmap(() -> finishRetirement(binding));
        binding.widget().onMap(() -> {
            if (states.containsKey(binding.id))
                binding.reveal();
        });
        return binding;
    }

    private boolean retirementFinished(RowBinding binding) {
        return rows.get(binding.id) != binding || !binding.widget().getMapped() || !binding.widget().getChildRevealed();
    }

    private void finishRetirement(RowBinding binding) {
        if (retiring.get(binding.id) != binding || !retirementFinished(binding) || retirementQueued || closed.get())
            return;
        retirementQueued = true;
        GLib.idleAdd(GLib.PRIORITY_DEFAULT_IDLE, () -> {
            retirementQueued = false;
            if (!closed.get() && retiring.values().removeIf(this::retirementFinished)) {
                syncModel(displayKeys());
                UiUpdates.visible(empty, lastHistory.isEmpty() && retiring.isEmpty());
                alignShortHistory();
                messages.queueAllocate();
            }
            return false;
        });
    }

    private List<String> displayKeys() {
        var keys = new ArrayList<String>(lastHistory.size() + 2);
        keys.add(SPACER);
        for (var message : lastHistory)
            keys.add(MESSAGE_PREFIX + message.messageId());
        keys.add(OPERATIONS);
        return retainRetiringRows(keys, modelKeys, retiring.keySet());
    }

    static List<String> retainRetiringRows(List<String> next, List<String> previous, Set<String> retiringIds) {
        var keys = new ArrayList<>(next);
        int before = keys.size() - 1;
        for (int i = previous.size() - 1; i >= 0; i--) {
            String key = previous.get(i);
            int position = keys.indexOf(key);
            if (position >= 0)
                before = position;
            else if (key.startsWith(MESSAGE_PREFIX) && retiringIds.contains(key.substring(MESSAGE_PREFIX.length())))
                keys.add(before, key);
        }
        return keys;
    }

    private void refreshBinding(RowBinding binding, RowState state) {
        if (!canReuse(binding.message, state.message())) {
            binding.dispose();
            var replacement = createBinding(binding.item, state.message());
            bound.put(binding.item, replacement);
            rows.put(binding.id, replacement);
            binding.item.setChild(replacement.widget());
            replacement.apply(state);
        } else
            binding.apply(state);
    }

    private void syncModel(List<String> next) {
        if (modelKeys.equals(next))
            return;
        Set<String> retained = new HashSet<>(next);
        for (int i = modelKeys.size() - 1; i >= 0;) {
            if (retained.contains(modelKeys.get(i))) {
                i--;
                continue;
            }
            int end = i + 1;
            while (i >= 0 && !retained.contains(modelKeys.get(i)))
                i--;
            int start = i + 1;
            modelKeys.subList(start, end).clear();
            model.splice(start, end - start, new String[0]);
        }
        for (int i = 0; i < next.size();) {
            String key = next.get(i);
            if (i < modelKeys.size() && key.equals(modelKeys.get(i))) {
                i++;
                continue;
            }
            int old = modelKeys.indexOf(key);
            if (old >= 0) {
                modelKeys.remove(old);
                model.splice(old, 1, new String[0]);
            }
            int end = i + 1;
            while (end < next.size() && !modelKeys.contains(next.get(end)))
                end++;
            List<String> additions = next.subList(i, end);
            modelKeys.addAll(i, additions);
            @Nullable
            String[] items = new @Nullable String[additions.size()];
            for (int j = 0; j < additions.size(); j++)
                items[j] = additions.get(j);
            model.splice(i, 0, items);
            i = end;
        }
    }

    private void setTopPadding(int height) {
        if (topPadding == height)
            return;
        topPadding = height;
        spacer.setSizeRequest(-1, height);
    }

    private boolean alignShortHistory() {
        if (modelKeys.size() <= 2) {
            setTopPadding(BASE_PADDING);
            return true;
        }
        int height = messages.getHeight(), width = messages.getWidth();
        var value = historyScroll.getVadjustment();
        if (!messages.getMapped() || height <= 0 || width <= 0 || value.getPageSize() <= 0)
            return false;
        if (rows.size() != modelKeys.size() - 2 || !spacer.getMapped()
                || operationCards.getVisible() && !operationCards.getMapped()) {
            if (retiring.isEmpty() && value.getUpper() - value.getPageSize() > topPadding - BASE_PADDING + 0.5) {
                setTopPadding(BASE_PADDING);
                return true;
            }
            return false;
        }
        var minimum = new Out<Integer>();
        var natural = new Out<Integer>();
        messages.measure(Orientation.VERTICAL, width, minimum, natural, null, null);
        Integer measured = messages.getVscrollPolicy() == ScrollablePolicy.NATURAL ? natural.get() : minimum.get();
        if (measured == null || measured < topPadding)
            return false;
        setTopPadding(paddingForHistory(height, measured, topPadding));
        return true;
    }

    static int paddingForHistory(int viewport, int measured, int currentPadding) {
        return Math.max(BASE_PADDING, viewport - (measured - currentPadding));
    }

    private int positionOf(String id) {
        return modelKeys.indexOf(MESSAGE_PREFIX + id);
    }

    private static final class ScrollRestore {

        final String anchor;
        final double delta, fallback;
        final boolean center, bottom;
        int frames, stable;
        boolean requested;
        ScrollGeometry previous;

        ScrollRestore(String anchor, double delta, boolean center, boolean bottom, double fallback) {
            this.anchor = anchor;
            this.delta = delta;
            this.center = center;
            this.bottom = bottom;
            this.fallback = fallback;
        }
    }

    private record ScrollGeometry(double lower, double upper, double page, double position, double target) {

        boolean stableAgainst(ScrollGeometry other) {
            return other != null && close(lower, other.lower) && close(upper, other.upper) && close(page, other.page)
                    && close(position, other.position) && close(target, other.target);
        }

        private static boolean close(double a, double b) {
            return Math.abs(a - b) <= 0.5;
        }
    }

    private void setInitialHistoryPositioning(boolean positioning) {
        if (positioningInitialHistory == positioning)
            return;
        positioningInitialHistory = positioning;
        historyScroll.setCanTarget(!positioning);
        if (positioning) {
            historyFade.reset();
            historyScroll.setOpacity(0);
            empty.setOpacity(0);
        } else {
            loadingReveal.setRevealChild(false);
            historyFade.play();
        }
    }

    private void userScroll() {
        if (positioningInitialHistory)
            return;
        historyNavigation = true;
        cancelRestore();
        forceBottomPeer = null;
        jumpMessage = null;
    }

    private void stopRestore() {
        if (restoreTick != 0) {
            int id = restoreTick;
            restoreTick = 0;
            messages.removeTickCallback(id);
        }
    }

    private void cancelRestore() {
        stopRestore();
        pendingRestore = null;
        setInitialHistoryPositioning(false);
    }

    private void finishRestore() {
        pendingRestore = null;
        restoreTick = 0;
        setInitialHistoryPositioning(false);
    }

    private void restoreScroll(ScrollRestore request) {
        stopRestore();
        pendingRestore = request;
        startRestore();
    }

    private void startRestore() {
        if (pendingRestore == null || restoreTick != 0 || closed.get() || !messages.getMapped())
            return;
        ScrollRestore request = pendingRestore;
        request.frames = 0;
        request.stable = 0;
        request.previous = null;
        request.requested = false;
        messages.queueAllocate();
        restoreTick = messages.addTickCallback((widget, clock) -> {
            if (closed.get() || pendingRestore != request) {
                restoreTick = 0;
                return false;
            }
            if (++request.frames > MAX_RESTORE_FRAMES) {
                if (request.bottom && request.frames == MAX_RESTORE_FRAMES + 1) {
                    var value = historyScroll.getVadjustment();
                    value.setValue(Math.max(value.getLower(), value.getUpper() - value.getPageSize()));
                    if (positioningInitialHistory)
                        return true;
                }
                finishRestore();
                return false;
            }
            if (messages.getHeight() <= 0 || historyScroll.getVadjustment().getPageSize() <= 0)
                return true;
            if (!request.requested) {
                request.requested = true;
                int target = request.anchor == null ? -1 : positionOf(request.anchor);
                var adjustment = historyScroll.getVadjustment();
                if (request.bottom && modelKeys.size() > 2 && (rows.size() != modelKeys.size() - 2
                        || !spacer.getMapped() || adjustment.getUpper() - adjustment.getPageSize() > 0.5))
                    target = operationCards.getVisible() ? modelKeys.indexOf(OPERATIONS) : modelKeys.size() - 2;
                if (target >= 0) {
                    RowBinding binding = request.anchor == null ? null : rows.get(request.anchor);
                    if (request.bottom || binding == null || !binding.bubble.bubble.getMapped())
                        messages.scrollTo(target, ListScrollFlags.NONE, null);
                }
                return true;
            }
            int padding = topPadding;
            if (!alignShortHistory() || topPadding != padding) {
                request.previous = null;
                request.stable = 0;
                return true;
            }
            var value = historyScroll.getVadjustment();
            if (value.getPageSize() <= 0)
                return true;
            double target = request.fallback;
            if (request.bottom)
                target = value.getUpper() - value.getPageSize();
            else if (request.anchor != null && states.containsKey(request.anchor)) {
                RowBinding binding = rows.get(request.anchor);
                if (binding == null || !binding.bubble.bubble.getMapped())
                    return true;
                try (var arena = Arena.ofConfined()) {
                    var bounds = new Rect(arena);
                    if (!binding.bubble.bubble.computeBounds(messages, bounds) || bounds.getHeight() <= 0)
                        return true;
                    target = value.getValue() + bounds.getY()
                            + (request.center ? (bounds.getHeight() - value.getPageSize()) / 2 : request.delta);
                }
            }
            double lower = value.getLower(), upper = value.getUpper(), page = value.getPageSize();
            target = Math.max(lower, Math.min(target, Math.max(lower, upper - page)));
            var geometry = new ScrollGeometry(lower, upper, page, value.getValue(), target);
            if (!geometry.stableAgainst(request.previous)) {
                request.stable = 0;
                request.previous = geometry;
                return true;
            }
            if (++request.stable < 2)
                return true;
            if (Math.abs(value.getValue() - target) > 0.5) {
                value.setValue(target);
                request.stable = 0;
                request.previous = null;
                return true;
            }
            if (!retiring.isEmpty())
                return true;
            finishRestore();
            return false;
        });
    }

    private static boolean sameLayout(List<ConversationMessage> a, List<ConversationMessage> b) {
        if (a.size() != b.size())
            return false;
        for (int i = 0; i < a.size(); i++) {
            ConversationMessage next = a.get(i), old = b.get(i);
            if (!sameContent(next, old) || !Objects.equals(next.attachment(), old.attachment()))
                return false;
        }
        return true;
    }

    private static boolean sameContent(ConversationMessage a, ConversationMessage b) {
        return sameStructure(a, b) && Objects.equals(a.text(), b.text()) && a.revision() == b.revision();
    }

    private static boolean sameStructure(ConversationMessage a, ConversationMessage b) {
        return a != null && b != null && Objects.equals(a.messageId(), b.messageId())
                && Objects.equals(a.peerId(), b.peerId()) && Objects.equals(a.sourceId(), b.sourceId())
                && a.createdAt() == b.createdAt() && a.outgoing() == b.outgoing()
                && Objects.equals(a.replyToMessageId(), b.replyToMessageId()) && a.forwarded() == b.forwarded();
    }

    private static boolean canReuse(ConversationMessage old, ConversationMessage next) {
        return sameStructure(old, next) && (old.attachment() == null && next.attachment() == null
                || old.attachment() != null && next.attachment() != null
                        && old.attachment().transferId().equals(next.attachment().transferId())
                        && old.attachment().presentation() == next.attachment().presentation());
    }

    private static final class RowBinding {

        final ListItem item;
        final String id;
        final MessageBubble bubble;
        final AttachmentWidgets attachment;
        private final Revealer wrapper = new Revealer();
        ConversationMessage message;
        private RowState applied;
        private boolean appearing;

        RowBinding(ListItem item, ConversationMessage message, Actions actions, FileOperations files) {
            this.item = item;
            this.message = message;
            id = message.messageId();
            attachment = message.attachment() == null ? null : new AttachmentWidgets(message, actions, files);
            bubble = new MessageBubble(message, attachment, actions);
            bubble.row.setMarginStart(14);
            bubble.row.setMarginEnd(24);
            wrapper.setTransitionType(RevealerTransitionType.NONE);
            wrapper.setChild(bubble.row);
            wrapper.setRevealChild(true);
            wrapper.setTransitionType(RevealerTransitionType.SLIDE_DOWN);
        }

        Revealer widget() {
            return wrapper;
        }

        void prepareAppearance() {
            appearing = true;
            wrapper.setTransitionType(RevealerTransitionType.NONE);
            wrapper.setRevealChild(false);
            wrapper.setTransitionType(RevealerTransitionType.CROSSFADE);
        }

        void retire() {
            if (!wrapper.getRevealChild())
                return;
            bubble.menu.dispose();
            bubble.clearSelection();
            wrapper.setSensitive(false);
            wrapper.setTransitionType(RevealerTransitionType.SLIDE_DOWN);
            wrapper.setRevealChild(false);
        }

        void reveal() {
            if (wrapper.getRevealChild() || appearing && !wrapper.getMapped())
                return;
            appearing = false;
            wrapper.setSensitive(true);
            wrapper.setRevealChild(true);
        }

        void apply(RowState state) {
            if (state.equals(applied))
                return;
            if (!message.equals(state.message())) {
                message = state.message();
                if (attachment != null)
                    attachment.updateMessage(message);
                bubble.update(message);
            }
            if (applied == null || !Objects.equals(applied.previous(), state.previous())
                    || !Objects.equals(applied.original(), state.original()) || applied.unread() != state.unread())
                bubble.context(state.previous(), state.original(), state.unread());
            bubble.highlight(state.highlighted());
            int margin = state.last() ? 12 : 4;
            if (bubble.row.getMarginBottom() != margin)
                bubble.row.setMarginBottom(margin);
            applied = state;
        }

        void releasePhoto() {
            if (attachment != null)
                attachment.releasePhoto();
        }

        void dispose() {
            bubble.menu.dispose();
            bubble.clearSelection();
            releasePhoto();
        }
    }

    void clearSelections() {
        for (RowBinding binding : rows.values())
            binding.bubble.clearSelection();
    }

    boolean menuOpen() {
        return rows.values().stream().anyMatch(binding -> binding.bubble.menu.isOpen());
    }

    boolean dismissMenu() {
        for (RowBinding binding : rows.values())
            if (binding.bubble.menu.dismiss())
                return true;
        return false;
    }

    private void clearMessages() {
        states = Map.of();
        animateIds.clear();
        retiring.clear();
        int count = modelKeys.size();
        modelKeys.clear();
        if (count > 0)
            model.splice(0, count, new String[0]);
        for (RowBinding binding : List.copyOf(bound.values()))
            unbind(binding.item);
        rows.clear();
        setTopPadding(BASE_PADDING);
    }
}
