package com.kasper.chatitems.bukkit;

import com.kasper.chatitems.ChatItems;
import com.kasper.chatitems.ChatTokens;
import com.kasper.chatitems.InventorySnapshot;
import com.kasper.chatitems.Jv;
import com.kasper.chatitems.ServerText;
import com.kasper.chatitems.SnapshotCache;
import com.kasper.chatitems.SnapshotType;
import com.kasper.chatitems.TokenType;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.TextComponent;
import net.kyori.adventure.text.TranslatableComponent;
import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.text.event.HoverEvent;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.TextDecoration;
import net.kyori.adventure.text.serializer.legacy.LegacyComponentSerializer;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.bukkit.ChatColor;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;

import java.lang.reflect.Method;
import java.util.List;
import java.util.Map;

/**
 * Native Kyori Adventure chat builder for Paper, Purpur, and Folia (1.18+ through 26.x).
 * Uses {@link ItemStack#asHoverEvent()} so 1.20.5+ / 26.x data components (enchantments, lore,
 * trims, custom names) are preserved in hover tooltips where BungeeCord's legacy API throws
 * {@link UnsupportedOperationException}.
 */
final class PaperChatBridge implements ChatLineSender {

    private static final Method TRANSLATABLE_FALLBACK = findMethod(
            TranslatableComponent.class, "fallback", String.class);
    private static final Method META_HAS_ITEM_NAME = findMethod(ItemMeta.class, "hasItemName");
    private static final Method META_ITEM_NAME = findMethod(ItemMeta.class, "itemName");

    PaperChatBridge() {
    }

    @Override
    public boolean supported() {
        return isSupported();
    }

    static boolean isSupported() {
        try {
            Player.class.getMethod("sendMessage", Component.class);
            ItemStack.class.getMethod("asHoverEvent");
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    @Override
    public Runnable prepareDelivery(
            Player recipient,
            Player sender,
            String senderDisplayName,
            String chatFormat,
            ChatTokens.ParseResult parsed,
            ItemStack heldItem,
            ItemStack offhandItem,
            List<ItemStack> hotbarItems,
            List<ItemStack> armorItems,
            InventorySnapshot<ItemStack> invSnapshot,
            InventorySnapshot<ItemStack> enderSnapshot,
            SnapshotCache<ItemStack> cache,
            Map<ItemStack, String> shulkerIds,
            String lang,
            long now,
            int ttlSeconds
    ) {
        Component line = buildChatLine(
                sender, senderDisplayName, chatFormat, parsed, heldItem, offhandItem,
                hotbarItems, armorItems, invSnapshot, enderSnapshot, cache, shulkerIds, lang, now, ttlSeconds);
        return () -> {
            if (recipient.isOnline()) {
                recipient.sendMessage(line);
            }
        };
    }

    private static Component buildChatLine(
            Player sender,
            String senderDisplayName,
            String chatFormat,
            ChatTokens.ParseResult parsed,
            ItemStack heldItem,
            ItemStack offhandItem,
            List<ItemStack> hotbarItems,
            List<ItemStack> armorItems,
            InventorySnapshot<ItemStack> invSnapshot,
            InventorySnapshot<ItemStack> enderSnapshot,
            SnapshotCache<ItemStack> cache,
            Map<ItemStack, String> shulkerIds,
            String lang,
            long now,
            int ttlSeconds
    ) {
        TextComponent.Builder out = Component.text();
        String fmt = chatFormat != null ? chatFormat : "<%1$s> %2$s";
        String withSender = fmt.replace("%1$s", senderDisplayName + ChatColor.RESET);
        int msgIdx = withSender.indexOf("%2$s");
        String prefixStr = msgIdx >= 0 ? withSender.substring(0, msgIdx) : "<" + senderDisplayName + ChatColor.RESET + "> ";
        String suffixStr = msgIdx >= 0 ? withSender.substring(msgIdx + 4) : "";
        if (!prefixStr.isEmpty()) {
            out.append(LegacyComponentSerializer.legacySection().deserialize(prefixStr));
        }

        for (ChatTokens.Segment seg : parsed.segments()) {
            if (!seg.isToken()) {
                if (!seg.text().isEmpty()) {
                    out.append(Component.text(seg.text()));
                }
                continue;
            }
            TokenType type = seg.tokenType();
            if (type == TokenType.ITEM) {
                out.append(buildItemComponent(
                        sender, heldItem, "chatitems.tag.empty_hand", "chatitems.tag.empty_hand.hover",
                        cache, shulkerIds, lang, now, ttlSeconds));
            } else if (type == TokenType.OFFHAND) {
                out.append(buildItemComponent(
                        sender, offhandItem, "chatitems.tag.empty_slot", "chatitems.tag.empty_slot.hover",
                        cache, shulkerIds, lang, now, ttlSeconds));
            } else if (type == TokenType.ARMOR) {
                appendArmorComponents(out, sender, armorItems, cache, shulkerIds, lang, now, ttlSeconds);
            } else if (type.hotbarIndex() >= 0) {
                int idx = type.hotbarIndex();
                ItemStack slotItem = idx < hotbarItems.size() ? hotbarItems.get(idx) : null;
                out.append(buildItemComponent(
                        sender, slotItem, "chatitems.tag.empty_slot", "chatitems.tag.empty_slot.hover",
                        cache, shulkerIds, lang, now, ttlSeconds));
            } else if (type == TokenType.INV && invSnapshot != null) {
                out.append(buildSnapshotComponent(invSnapshot, lang));
            } else if (type == TokenType.ENDER && enderSnapshot != null) {
                out.append(buildSnapshotComponent(enderSnapshot, lang));
            }
        }

        if (!suffixStr.isEmpty()) {
            out.append(LegacyComponentSerializer.legacySection().deserialize(suffixStr));
        }
        return out.build();
    }

    private static void appendArmorComponents(
            TextComponent.Builder out,
            Player sender,
            List<ItemStack> armorItems,
            SnapshotCache<ItemStack> cache,
            Map<ItemStack, String> shulkerIds,
            String lang,
            long now,
            int ttlSeconds
    ) {
        boolean any = false;
        for (ItemStack piece : armorItems) {
            if (piece != null && piece.getType() != Material.AIR && piece.getAmount() > 0) {
                if (any) {
                    out.append(Component.space());
                }
                out.append(buildItemComponent(
                        sender, piece, "chatitems.tag.empty_slot", "chatitems.tag.empty_slot.hover",
                        cache, shulkerIds, lang, now, ttlSeconds));
                any = true;
            }
        }
        if (!any) {
            out.append(Component.text(ServerText.translate(lang, "chatitems.tag.empty_armor"), NamedTextColor.GRAY)
                    .hoverEvent(HoverEvent.showText(
                            Component.text(ServerText.translate(lang, "chatitems.tag.empty_armor.hover"), NamedTextColor.GRAY))));
        }
    }

    private static Component buildItemComponent(
            Player sender,
            ItemStack stack,
            String emptyKey,
            String emptyHoverKey,
            SnapshotCache<ItemStack> cache,
            Map<ItemStack, String> shulkerIds,
            String lang,
            long now,
            int ttlSeconds
    ) {
        if (stack == null || stack.getType() == Material.AIR || stack.getAmount() <= 0) {
            return Component.text(ServerText.translate(lang, emptyKey), NamedTextColor.GRAY)
                    .hoverEvent(HoverEvent.showText(
                            Component.text(ServerText.translate(lang, emptyHoverKey), NamedTextColor.GRAY)));
        }
        Component tag = Component.text()
                .append(Component.text("["))
                .append(resolveItemName(stack))
                .append(Component.text(ChatItems.countSuffix(stack.getAmount()) + "]"))
                .color(rarityColor(stack))
                .build();
        try {
            tag = tag.hoverEvent(stack.asHoverEvent());
        } catch (Throwable ignored) {
            // keep text tag if an exotic item mock rejects hover serialization
        }
        String viewId = ChatItemsBukkit.resolveOrStoreItemView(sender, stack, cache, shulkerIds, now, ttlSeconds);
        if (viewId != null) {
            tag = tag.clickEvent(ClickEvent.runCommand(ChatItems.VIEW_COMMAND_PREFIX + viewId));
        }
        return tag;
    }

    private static Component buildSnapshotComponent(InventorySnapshot<ItemStack> snapshot, String lang) {
        boolean isInv = snapshot.type() == SnapshotType.INV;
        String labelKey = isInv ? "chatitems.tag.inv" : "chatitems.tag.ender";
        String hoverKey = isInv ? "chatitems.tag.inv.hover" : "chatitems.tag.ender.hover";
        NamedTextColor color = isInv ? NamedTextColor.AQUA : NamedTextColor.LIGHT_PURPLE;
        return Component.text(ServerText.translate(lang, labelKey, snapshot.ownerName()), color)
                .clickEvent(ClickEvent.runCommand(ChatItems.VIEW_COMMAND_PREFIX + snapshot.id()))
                .hoverEvent(HoverEvent.showText(
                        Component.text(ServerText.translate(lang, hoverKey, snapshot.ownerName()), NamedTextColor.GRAY)));
    }

    static Component resolveItemName(ItemStack stack) {
        String fallback = ChatItemsBukkit.itemDisplayName(stack);
        ItemMeta meta = stack.getItemMeta();
        if (meta != null) {
            if (meta.hasDisplayName()) {
                Component dn = meta.displayName();
                Component valid = validateComponent(dn, fallback);
                if (valid != null) {
                    return valid.decorationIfAbsent(TextDecoration.ITALIC, TextDecoration.State.TRUE);
                }
            }
            if (META_HAS_ITEM_NAME != null && META_ITEM_NAME != null) {
                try {
                    if (Boolean.TRUE.equals(META_HAS_ITEM_NAME.invoke(meta))) {
                        Object raw = META_ITEM_NAME.invoke(meta);
                        if (raw instanceof Component) {
                            Component valid = validateComponent((Component) raw, fallback);
                            if (valid != null) {
                                return valid;
                            }
                        }
                    }
                } catch (Throwable ignored) {
                    // older Paper API
                }
            }
        }
        String key = ChatItemsBukkit.itemTranslationKey(stack);
        if (!Jv.isBlank(key) && !"block.minecraft.air".equals(key) && !"item.minecraft.air".equals(key)) {
            return applyFallback(Component.translatable(key), fallback);
        }
        return Component.text(fallback);
    }

    private static Component validateComponent(Component candidate, String fallback) {
        if (candidate == null) {
            return null;
        }
        if (candidate instanceof TranslatableComponent) {
            TranslatableComponent tc = (TranslatableComponent) candidate;
            String key = tc.key();
            if (!Jv.isBlank(key) && !"block.minecraft.air".equals(key) && !"item.minecraft.air".equals(key)) {
                return applyFallback(tc, fallback);
            }
        }
        String plain = PlainTextComponentSerializer.plainText().serialize(candidate);
        if (!Jv.isBlank(plain)) {
            return candidate;
        }
        return null;
    }

    private static Component applyFallback(TranslatableComponent tc, String fallback) {
        if (TRANSLATABLE_FALLBACK != null && !Jv.isBlank(fallback)) {
            try {
                Object updated = TRANSLATABLE_FALLBACK.invoke(tc, fallback);
                if (updated instanceof Component) {
                    return (Component) updated;
                }
            } catch (Throwable ignored) {
                // Adventure < 4.13.0 (Paper 1.18.2 - 1.19.2)
            }
        }
        return tc;
    }

    private static NamedTextColor rarityColor(ItemStack stack) {
        String rarity = ChatItemsBukkit.resolveRarityColorName(stack);
        if ("LIGHT_PURPLE".equals(rarity)) {
            return NamedTextColor.LIGHT_PURPLE;
        }
        if ("AQUA".equals(rarity)) {
            return NamedTextColor.AQUA;
        }
        if ("YELLOW".equals(rarity)) {
            return NamedTextColor.YELLOW;
        }
        return NamedTextColor.WHITE;
    }

    private static Method findMethod(Class<?> owner, String name, Class<?>... params) {
        try {
            return owner.getMethod(name, params);
        } catch (Throwable ignored) {
            return null;
        }
    }
}
