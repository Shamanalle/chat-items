package com.kasper.chatitems.server;

import com.kasper.chatitems.ChatItems;
import com.kasper.chatitems.ChatTokens;
import com.kasper.chatitems.InventorySnapshot;
import com.kasper.chatitems.Jv;
import com.kasper.chatitems.ModLog;
import com.kasper.chatitems.ServerSettings;
import com.kasper.chatitems.ServerText;
import com.kasper.chatitems.SnapshotCache;
import com.kasper.chatitems.SnapshotType;
import com.kasper.chatitems.TokenType;
import net.minecraft.ChatFormatting;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.network.chat.Style;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.SimpleContainer;
import net.minecraft.world.SimpleMenuProvider;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Shared server-side chat decorator and read-only snapshot opener for Fabric, Forge, and NeoForge.
 */
public final class ChatItemsServer {

    public static final int MAX_CONTAINER_DEPTH = 4;
    private static final int MAX_COMPONENT_DEPTH = 8;
    private static final int[] EMPTY_PATH = new int[0];
    private static final long PENDING_COMPAT_TTL_MS = 5000L;

    private static final SnapshotCache<ItemStack> CACHE = new SnapshotCache<>();
    private static final Map<UUID, PendingCompatChat> PENDING_COMPAT = new ConcurrentHashMap<>();

    /** 0 = unchecked, 1 = InGame Messenger present, -1 = not installed. */
    private static volatile int igmState;
    private static Method igmPlatformGet;
    private static Method igmPlatformServer;
    private static Method igmMayChat;

    private static final class PendingCompatChat {
        final Component decorated;
        final long createdAtMillis;

        PendingCompatChat(Component decorated, long createdAtMillis) {
            this.decorated = decorated;
            this.createdAtMillis = createdAtMillis;
        }
    }

    private ChatItemsServer() {
    }

    public static SnapshotCache<ItemStack> cache() {
        return CACHE;
    }

    private static final class DecorationState {
        final ServerPlayer sender;
        final ServerSettings settings;
        final String lang;
        final long now;
        int remainingTokens;
        InventorySnapshot<ItemStack> invSnapshot;
        InventorySnapshot<ItemStack> enderSnapshot;

        DecorationState(ServerPlayer sender, ServerSettings settings, String lang, long now) {
            this.sender = sender;
            this.settings = settings;
            this.lang = lang;
            this.now = now;
            this.remainingTokens = settings.maxTokens();
        }

        InventorySnapshot<ItemStack> inv() {
            if (invSnapshot == null) {
                invSnapshot = captureInventory(sender, now, settings.snapshotTtlSeconds());
            }
            return invSnapshot;
        }

        InventorySnapshot<ItemStack> ender() {
            if (enderSnapshot == null) {
                enderSnapshot = captureEnder(sender, now, settings.snapshotTtlSeconds());
            }
            return enderSnapshot;
        }
    }

    /**
     * Replaces {@code [item]} (and aliases {@code [i]}, {@code [hand]}), {@code [offhand]}, {@code [armor]},
     * {@code [slot1-9]}, {@code [inv]}, and {@code [ender]} in {@code original} (preserving upstream styles
     * and non-plain components) or {@code rawText} with rich hover/click components. Returns {@code original}
     * unchanged if no active tokens are present or if the player is on cooldown.
     */
    public static Component decorateChat(ServerPlayer sender, String rawText, Component original) {
        if (sender == null) {
            return original;
        }
        try {
            ServerSettings settings = ChatItems.settings();
            settings.reloadIfChanged();
            int treeTokens = original != null
                    ? countTokensInTree(original, settings, settings.maxTokens(), 0)
                    : 0;
            ChatTokens.ParseResult rawParsed = null;
            if (treeTokens <= 0) {
                if (rawText == null || rawText.isEmpty()) {
                    return original;
                }
                rawParsed = ChatTokens.parse(rawText, settings);
                if (!rawParsed.hasTokens()) {
                    return original;
                }
            }

            long now = System.currentTimeMillis();
            String lang = languageOf(sender);
            if (!ChatItems.cooldowns().tryAcquire(sender.getUUID(), now, settings.cooldownSeconds())) {
                int waitSec = ChatItems.cooldowns().checkRemainingSeconds(
                        sender.getUUID(), now, settings.cooldownSeconds());
                MutableComponent notice = McCompat.literal(
                        ServerText.translate(lang, "chatitems.cooldown.wait", String.valueOf(waitSec)))
                        .withStyle(ChatFormatting.RED);
                McCompat.sendSystemMessage(sender, notice);
                return original;
            }

            DecorationState state = new DecorationState(sender, settings, lang, now);
            if (treeTokens > 0) {
                MutableComponent decorated = rewriteTree(original, Style.EMPTY, state, 0);
                return decorated != null ? decorated : original;
            }
            List<MutableComponent> parts = renderSegments(rawParsed.segments(), Style.EMPTY, state);
            return parts.isEmpty() ? original : joinParts(parts);
        } catch (RuntimeException e) {
            ModLog.failure("Decorating chat message", e);
            return original;
        }
    }

    private static int countTokensInTree(Component node, ServerSettings settings, int remaining, int depth) {
        if (node == null || remaining <= 0 || depth > MAX_COMPONENT_DEPTH) {
            return 0;
        }
        int found = 0;
        String plain = McCompat.plainLiteralText(node);
        if (plain != null) {
            if (!plain.isEmpty()) {
                int count = ChatTokens.parse(plain, settings, null, remaining).tokenCount();
                found += count;
                remaining -= count;
            }
        } else {
            for (Component arg : McCompat.translatableComponentArgs(node)) {
                if (remaining <= 0) {
                    break;
                }
                int count = countTokensInTree(arg, settings, remaining, depth + 1);
                found += count;
                remaining -= count;
            }
        }
        for (Component sibling : node.getSiblings()) {
            if (remaining <= 0) {
                break;
            }
            int count = countTokensInTree(sibling, settings, remaining, depth + 1);
            found += count;
            remaining -= count;
        }
        return found;
    }

    private static MutableComponent rewriteTree(Component node, Style parentStyle, DecorationState state, int depth) {
        if (node == null) {
            return null;
        }
        if (depth > MAX_COMPONENT_DEPTH) {
            return node.copy();
        }
        Style merged = node.getStyle().applyTo(parentStyle);
        String plain = McCompat.plainLiteralText(node);
        List<MutableComponent> parts = new ArrayList<>();
        if (plain != null) {
            if (!plain.isEmpty()) {
                ChatTokens.ParseResult parsed = ChatTokens.parse(plain, state.settings, null, state.remainingTokens);
                state.remainingTokens -= parsed.tokenCount();
                parts.addAll(renderSegments(parsed.segments(), merged, state));
            }
        } else {
            parts.add(McCompat.rewriteTranslatableArgs(node, merged, arg -> {
                MutableComponent rewritten = rewriteTree(arg, Style.EMPTY, state, depth + 1);
                return rewritten != null ? rewritten : arg.copy();
            }));
        }
        for (Component sibling : node.getSiblings()) {
            MutableComponent rewrittenSib = rewriteTree(sibling, merged, state, depth + 1);
            if (rewrittenSib != null) {
                parts.add(rewrittenSib);
            }
        }
        return parts.isEmpty() ? null : joinParts(parts);
    }

    private static List<MutableComponent> renderSegments(
            List<ChatTokens.Segment> segments,
            Style textStyle,
            DecorationState state
    ) {
        List<MutableComponent> parts = new ArrayList<>(segments.size());
        int ttl = state.settings.snapshotTtlSeconds();
        for (ChatTokens.Segment seg : segments) {
            if (!seg.isToken()) {
                if (!seg.text().isEmpty()) {
                    MutableComponent lit = McCompat.literal(seg.text());
                    if (!textStyle.isEmpty()) {
                        lit.setStyle(textStyle);
                    }
                    parts.add(lit);
                }
                continue;
            }
            TokenType type = seg.tokenType();
            if (type == TokenType.ITEM) {
                parts.add(formatHeldItem(state.sender, state.lang, state.now, ttl));
            } else if (type == TokenType.OFFHAND) {
                parts.add(formatOffhandItem(state.sender, state.lang, state.now, ttl));
            } else if (type == TokenType.ARMOR) {
                parts.add(formatArmor(state.sender, state.lang, state.now, ttl));
            } else if (type.hotbarIndex() >= 0) {
                parts.add(formatHotbarSlot(state.sender, type.hotbarIndex(), state.lang, state.now, ttl));
            } else if (type == TokenType.INV) {
                parts.add(formatSnapshotTag(state.inv(), state.lang));
            } else if (type == TokenType.ENDER) {
                parts.add(formatSnapshotTag(state.ender(), state.lang));
            }
        }
        return parts;
    }

    private static MutableComponent joinParts(List<MutableComponent> parts) {
        if (parts.isEmpty()) {
            return McCompat.styledRoot();
        }
        if (parts.size() == 1) {
            return parts.get(0);
        }
        if (parts.get(0).getStyle().isEmpty()) {
            MutableComponent out = parts.get(0);
            for (int i = 1; i < parts.size(); i++) {
                out.append(parts.get(i));
            }
            return out;
        }
        MutableComponent out = McCompat.styledRoot();
        for (MutableComponent part : parts) {
            out.append(part);
        }
        return out;
    }

    private static MutableComponent formatHeldItem(ServerPlayer sender, String lang, long now, int ttlSeconds) {
        ItemStack held = sender.getMainHandItem();
        if (held == null || held.isEmpty()) {
            held = sender.getOffhandItem();
        }
        return formatItemStack(
                sender, held, "chatitems.tag.empty_hand", "chatitems.tag.empty_hand.hover", lang, now, ttlSeconds);
    }

    private static MutableComponent formatOffhandItem(ServerPlayer sender, String lang, long now, int ttlSeconds) {
        return formatItemStack(
                sender, sender.getOffhandItem(), "chatitems.tag.empty_slot", "chatitems.tag.empty_slot.hover", lang, now, ttlSeconds);
    }

    private static MutableComponent formatHotbarSlot(ServerPlayer sender, int hotbarIndex, String lang, long now, int ttlSeconds) {
        ItemStack stack = McCompat.getInventoryItem(sender, hotbarIndex);
        return formatItemStack(
                sender, stack, "chatitems.tag.empty_slot", "chatitems.tag.empty_slot.hover", lang, now, ttlSeconds);
    }

    private static MutableComponent formatArmor(ServerPlayer sender, String lang, long now, int ttlSeconds) {
        EquipmentSlot[] armorOrder = {
                EquipmentSlot.HEAD, EquipmentSlot.CHEST, EquipmentSlot.LEGS, EquipmentSlot.FEET
        };
        List<MutableComponent> pieces = new ArrayList<>(7);
        for (EquipmentSlot slot : armorOrder) {
            ItemStack piece = sender.getItemBySlot(slot);
            if (piece != null && !piece.isEmpty()) {
                if (!pieces.isEmpty()) {
                    pieces.add(McCompat.literal(" "));
                }
                pieces.add(formatItemStack(
                        sender, piece, "chatitems.tag.empty_slot", "chatitems.tag.empty_slot.hover", lang, now, ttlSeconds));
            }
        }
        if (pieces.isEmpty()) {
            Component hover = McCompat.literal(ServerText.translate(lang, "chatitems.tag.empty_armor.hover"))
                    .withStyle(ChatFormatting.GRAY);
            return McCompat.literal(ServerText.translate(lang, "chatitems.tag.empty_armor"))
                    .withStyle(style -> style.withColor(ChatFormatting.GRAY)
                            .withHoverEvent(McCompat.hoverText(hover)));
        }
        return joinParts(pieces);
    }

    private static MutableComponent formatItemStack(
            ServerPlayer sender,
            ItemStack stack,
            String emptyKey,
            String emptyHoverKey,
            String lang,
            long now,
            int ttlSeconds
    ) {
        if (stack == null || stack.isEmpty()) {
            Component hover = McCompat.literal(ServerText.translate(lang, emptyHoverKey))
                    .withStyle(ChatFormatting.GRAY);
            return McCompat.literal(ServerText.translate(lang, emptyKey))
                    .withStyle(style -> style.withColor(ChatFormatting.GRAY)
                            .withHoverEvent(McCompat.hoverText(hover)));
        }
        ItemStack copy = stack.copy();
        ChatFormatting rarityColor = McCompat.rarityColor(copy);
        MutableComponent tag = McCompat.literal("[")
                .append(McCompat.itemName(copy))
                .append(McCompat.literal(ChatItems.countSuffix(copy.getCount()) + "]"));
        String plainName = McCompat.itemPlainName(copy);
        List<ItemStack> shulkerContents = McCompat.shulkerItems(copy);
        String viewId;
        if (shulkerContents != null) {
            InventorySnapshot<ItemStack> shulkerSnapshot = CACHE.storeShulker(
                    sender.getUUID(), plainName, shulkerContents, now, ttlSeconds);
            viewId = shulkerSnapshot.id();
        } else {
            InventorySnapshot<ItemStack> itemSnapshot = CACHE.storeItem(
                    sender.getUUID(), plainName, copy.copy(), now, ttlSeconds);
            viewId = itemSnapshot.id();
        }
        return tag.withStyle(style -> style.withColor(rarityColor)
                .withHoverEvent(McCompat.hoverItem(copy))
                .withClickEvent(McCompat.clickRunCommand(ChatItems.VIEW_COMMAND_PREFIX + viewId)));
    }

    private static MutableComponent formatSnapshotTag(InventorySnapshot<ItemStack> snapshot, String lang) {
        boolean isInv = snapshot.type() == SnapshotType.INV;
        String labelKey = isInv ? "chatitems.tag.inv" : "chatitems.tag.ender";
        String hoverKey = isInv ? "chatitems.tag.inv.hover" : "chatitems.tag.ender.hover";
        ChatFormatting color = isInv ? ChatFormatting.AQUA : ChatFormatting.LIGHT_PURPLE;
        Component hover = McCompat.literal(ServerText.translate(lang, hoverKey, snapshot.ownerName()))
                .withStyle(ChatFormatting.GRAY);
        return McCompat.literal(ServerText.translate(lang, labelKey, snapshot.ownerName()))
                .withStyle(style -> style.withColor(color)
                        .withClickEvent(McCompat.clickRunCommand(ChatItems.VIEW_COMMAND_PREFIX + snapshot.id()))
                        .withHoverEvent(McCompat.hoverText(hover)));
    }

    private static InventorySnapshot<ItemStack> captureInventory(ServerPlayer player, long now, int ttlSeconds) {
        List<ItemStack> main = new ArrayList<>(InventorySnapshot.INV_MAIN_SIZE);
        for (int i = 0; i < InventorySnapshot.INV_MAIN_SIZE; i++) {
            ItemStack item = McCompat.getInventoryItem(player, i);
            main.add(item == null || item.isEmpty() ? ItemStack.EMPTY : item.copy());
        }
        List<ItemStack> armor = Jv.listOf(
                copySlot(player, EquipmentSlot.HEAD),
                copySlot(player, EquipmentSlot.CHEST),
                copySlot(player, EquipmentSlot.LEGS),
                copySlot(player, EquipmentSlot.FEET)
        );
        ItemStack offhand = copySlot(player, EquipmentSlot.OFFHAND);
        return CACHE.storeInventory(
                player.getUUID(), player.getName().getString(), main, armor, offhand, now, ttlSeconds);
    }

    private static InventorySnapshot<ItemStack> captureEnder(ServerPlayer player, long now, int ttlSeconds) {
        List<ItemStack> ender = new ArrayList<>(InventorySnapshot.ENDER_SIZE);
        for (int i = 0; i < InventorySnapshot.ENDER_SIZE; i++) {
            ItemStack item = player.getEnderChestInventory().getItem(i);
            ender.add(item == null || item.isEmpty() ? ItemStack.EMPTY : item.copy());
        }
        return CACHE.storeEnder(
                player.getUUID(), player.getName().getString(), ender, now, ttlSeconds);
    }

    private static ItemStack copySlot(ServerPlayer player, EquipmentSlot slot) {
        ItemStack item = player.getItemBySlot(slot);
        return item == null || item.isEmpty() ? ItemStack.EMPTY : item.copy();
    }

    /**
     * Opens the read-only chest screen for {@code snapshotId} to {@code viewer}.
     *
     * @return {@code true} if the snapshot was found and opened, {@code false} if expired/missing
     */
    public static boolean openSnapshot(ServerPlayer viewer, String snapshotId) {
        return openContainerPath(viewer, snapshotId, EMPTY_PATH);
    }

    /**
     * Opens a 4-row read-only container view for the shulker box or bundle in {@code chestSlot} of
     * {@code parentSnapshotId}, with a Back button in slot {@link InventorySnapshot#SHULKER_BACK_SLOT}.
     */
    public static boolean openShulkerSlot(ServerPlayer viewer, String parentSnapshotId, int chestSlot) {
        return openContainerPath(viewer, parentSnapshotId, new int[]{chestSlot});
    }

    /**
     * Opens either the root snapshot ({@code slotPath.length == 0}) or a nested shulker/bundle container
     * reached by following {@code slotPath} up to {@link #MAX_CONTAINER_DEPTH}.
     */
    public static boolean openContainerPath(ServerPlayer viewer, String snapshotId, int[] slotPath) {
        if (viewer == null) {
            return false;
        }
        int[] path = slotPath == null || slotPath.length == 0 ? EMPTY_PATH : slotPath.clone();
        if (path.length > MAX_CONTAINER_DEPTH) {
            return false;
        }
        String lang = languageOf(viewer);
        InventorySnapshot<ItemStack> root = CACHE.get(snapshotId, System.currentTimeMillis());
        if (root == null) {
            MutableComponent expired = McCompat.literal(ServerText.translate(lang, "chatitems.snapshot.expired"))
                    .withStyle(ChatFormatting.RED);
            McCompat.sendSystemMessage(viewer, expired);
            return false;
        }
        ItemStack pane = McCompat.separatorPane();
        String inspectHint = ServerText.translate(lang, "chatitems.gui.inspect.hint");
        List<ItemStack> rootSlots = root.toChestSlots(ItemStack.EMPTY, pane);
        String id = root.id();

        if (path.length == 0) {
            int size = root.type().chestSize();
            int rows = root.type().rows();
            SimpleContainer container = new SimpleContainer(size);
            for (int i = 0; i < size && i < rootSlots.size(); i++) {
                ItemStack stack = rootSlots.get(i);
                if (stack == null || stack.isEmpty()) {
                    container.setItem(i, ItemStack.EMPTY);
                } else if (McCompat.shulkerItems(stack) != null) {
                    container.setItem(i, McCompat.withInspectHint(stack, inspectHint));
                } else {
                    container.setItem(i, stack.copy());
                }
            }
            String titleKey = root.type() == SnapshotType.INV
                    ? "chatitems.gui.inv.title"
                    : root.type() == SnapshotType.ENDER
                    ? "chatitems.gui.ender.title"
                    : "chatitems.gui.shulker.title";
            Component title = McCompat.literal(ServerText.translate(lang, titleKey, root.ownerName()));
            viewer.openMenu(new SimpleMenuProvider(
                    (syncId, playerInv, p) -> new ReadOnlyChestMenu(syncId, playerInv, container, rows, id, EMPTY_PATH),
                    title));
            return true;
        }

        List<ItemStack> currentSlots = rootSlots;
        ItemStack currentContainer = ItemStack.EMPTY;
        String parentLabel = root.ownerName();
        for (int depth = 0; depth < path.length; depth++) {
            int slot = path[depth];
            int limit = depth == 0 ? currentSlots.size() : InventorySnapshot.SHULKER_SIZE;
            if (slot < 0 || slot >= limit || slot >= currentSlots.size()) {
                return false;
            }
            if (depth > 0) {
                parentLabel = McCompat.itemPlainName(currentContainer);
            }
            ItemStack candidate = currentSlots.get(slot);
            List<ItemStack> inner = McCompat.shulkerItems(candidate);
            if (inner == null) {
                return false;
            }
            currentContainer = candidate;
            currentSlots = inner;
        }

        ItemStack back = McCompat.backButton(
                ServerText.translate(lang, "chatitems.gui.shulker.back", parentLabel),
                ServerText.translate(lang, "chatitems.gui.back.hint"));
        List<ItemStack> viewSlots = InventorySnapshot.toShulkerWithBackSlots(currentSlots, ItemStack.EMPTY, pane, back);
        SimpleContainer container = new SimpleContainer(InventorySnapshot.SHULKER_WITH_BACK_SIZE);
        boolean canDrillDeeper = path.length < MAX_CONTAINER_DEPTH;
        for (int i = 0; i < InventorySnapshot.SHULKER_WITH_BACK_SIZE && i < viewSlots.size(); i++) {
            ItemStack item = viewSlots.get(i);
            if (item == null || item.isEmpty()) {
                container.setItem(i, ItemStack.EMPTY);
            } else if (canDrillDeeper && i < InventorySnapshot.SHULKER_SIZE && McCompat.shulkerItems(item) != null) {
                container.setItem(i, McCompat.withInspectHint(item, inspectHint));
            } else {
                container.setItem(i, item.copy());
            }
        }
        Component title = McCompat.literal(
                ServerText.translate(lang, "chatitems.gui.shulker.title", McCompat.itemPlainName(currentContainer)));
        viewer.openMenu(new SimpleMenuProvider(
                (syncId, playerInv, p) -> new ReadOnlyChestMenu(
                        syncId, playerInv, container, InventorySnapshot.SHULKER_WITH_BACK_ROWS, id, path),
                title));
        return true;
    }

    /**
     * Handles clicks inside a {@link ReadOnlyChestMenu}: clicking a shulker box or bundle drills into
     * its contents (up to {@link #MAX_CONTAINER_DEPTH}), and clicking the Back arrow returns one level up.
     */
    public static void onMenuClick(Player player, String snapshotId, int[] slotPath, int slotId) {
        if (!(player instanceof ServerPlayer) || snapshotId == null || slotId < 0) {
            return;
        }
        ServerPlayer viewer = (ServerPlayer) player;
        int[] path = slotPath == null ? EMPTY_PATH : slotPath;
        if (path.length > 0 && slotId == InventorySnapshot.SHULKER_BACK_SLOT) {
            int[] parentPath = Arrays.copyOf(path, path.length - 1);
            McCompat.runOnServer(viewer, () -> openContainerPath(viewer, snapshotId, parentPath));
            return;
        }
        if (path.length >= MAX_CONTAINER_DEPTH) {
            return;
        }
        int topSlots = path.length > 0 ? InventorySnapshot.SHULKER_SIZE : viewer.containerMenu.slots.size();
        if (slotId >= topSlots || slotId >= viewer.containerMenu.slots.size()) {
            return;
        }
        if (path.length == 0) {
            InventorySnapshot<ItemStack> snapshot = CACHE.get(snapshotId, System.currentTimeMillis());
            if (snapshot == null || slotId >= snapshot.type().chestSize()) {
                return;
            }
            List<ItemStack> slots = snapshot.toChestSlots(ItemStack.EMPTY, ItemStack.EMPTY);
            if (slotId < slots.size() && McCompat.shulkerItems(slots.get(slotId)) != null) {
                McCompat.runOnServer(viewer, () -> openContainerPath(viewer, snapshotId, new int[]{slotId}));
            }
            return;
        }
        ItemStack clicked = viewer.containerMenu.getSlot(slotId).getItem();
        if (McCompat.shulkerItems(clicked) != null) {
            int[] nextPath = Arrays.copyOf(path, path.length + 1);
            nextPath[path.length] = slotId;
            McCompat.runOnServer(viewer, () -> openContainerPath(viewer, snapshotId, nextPath));
        }
    }

    public static String languageOf(ServerPlayer player) {
        if (player != null) {
            String lang = PlayerLanguage.of(player);
            if (!Jv.isBlank(lang)) {
                return lang;
            }
        }
        return ChatItems.settings().language();
    }

    /**
     * Decorates chat on Fabric and, when InGame Messenger is active on the server, stages the rich
     * component so {@link #consumeAndDeliverCompatChat(ServerPlayer)} can broadcast it intact before
     * InGame Messenger flattens {@code ChatType.CHAT} lines to plain strings.
     */
    public static Component decorateFabricChat(ServerPlayer sender, String rawText, Component original) {
        if (sender != null) {
            PENDING_COMPAT.remove(sender.getUUID());
        }
        Component decorated = decorateChat(sender, rawText, original);
        if (decorated != original && sender != null && isInGameMessengerActive()) {
            PENDING_COMPAT.put(sender.getUUID(), new PendingCompatChat(decorated, System.currentTimeMillis()));
        }
        return decorated;
    }

    /**
     * Consumes a staged Fabric chat component for {@code sender} and delivers it as a rich system chat
     * line if InGame Messenger is active. Returns {@code true} when the chat event should be cancelled.
     */
    public static boolean consumeAndDeliverCompatChat(ServerPlayer sender) {
        if (sender == null) {
            return false;
        }
        PendingCompatChat pending = PENDING_COMPAT.remove(sender.getUUID());
        if (pending == null || System.currentTimeMillis() - pending.createdAtMillis > PENDING_COMPAT_TTL_MS) {
            return false;
        }
        return deliverCompatChat(sender, pending.decorated);
    }

    public static void clearPendingCompatChat(UUID playerId) {
        if (playerId != null) {
            PENDING_COMPAT.remove(playerId);
        }
    }

    /**
     * When InGame Messenger is active on the server, broadcasts {@code decoratedBody} as a rich
     * {@code chat.type.text} component so InGame Messenger preserves item hover tooltips, rarity colors,
     * and snapshot click events in both live bubbles and chat history.
     *
     * @return {@code true} if handled (caller should cancel the plain {@code ChatType.CHAT} event)
     */
    public static boolean deliverCompatChat(ServerPlayer sender, Component decoratedBody) {
        if (sender == null || decoratedBody == null || !isInGameMessengerActive()) {
            return false;
        }
        try {
            Object allowed = igmMayChat.invoke(null, sender);
            if (Boolean.FALSE.equals(allowed)) {
                return true;
            }
            McCompat.broadcastSystemChat(sender, decoratedBody);
            return true;
        } catch (Throwable t) {
            ModLog.failure("Delivering rich chat line for InGame Messenger", t);
            return false;
        }
    }

    public static boolean isInGameMessengerActive() {
        int state = igmState;
        if (state == 0) {
            state = initInGameMessenger();
        }
        if (state < 0) {
            return false;
        }
        try {
            Object platform = igmPlatformGet.invoke(null);
            return platform != null && igmPlatformServer.invoke(platform) != null;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static synchronized int initInGameMessenger() {
        if (igmState != 0) {
            return igmState;
        }
        for (ClassLoader loader : new ClassLoader[]{
                ChatItemsServer.class.getClassLoader(),
                Thread.currentThread().getContextClassLoader()
        }) {
            if (loader == null) {
                continue;
            }
            try {
                Class<?> igmClass = Class.forName("com.sinuxoff.ingamemessenger.InGameMessenger", false, loader);
                Class<?> platformClass = Class.forName("com.sinuxoff.ingamemessenger.Platform", false, loader);
                igmPlatformGet = platformClass.getMethod("get");
                igmPlatformServer = platformClass.getMethod("server");
                igmMayChat = igmClass.getMethod("mayChat", ServerPlayer.class);
                igmState = 1;
                return 1;
            } catch (ClassNotFoundException ignored) {
                // try next classloader
            } catch (Throwable t) {
                ModLog.failure("Linking InGame Messenger compatibility bridge", t);
                igmState = -1;
                return -1;
            }
        }
        igmState = -1;
        return -1;
    }
}
