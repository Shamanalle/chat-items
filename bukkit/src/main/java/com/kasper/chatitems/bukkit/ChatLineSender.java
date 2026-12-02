package com.kasper.chatitems.bukkit;

import com.kasper.chatitems.ChatTokens;
import com.kasper.chatitems.InventorySnapshot;
import com.kasper.chatitems.SnapshotCache;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;

import java.util.List;
import java.util.Map;

/**
 * Prepares per-recipient chat delivery tasks using Paper's native Adventure API when available
 * on Java 17+ servers, avoiding BungeeCord's lack of 1.20.5+ / 26.x data-component hover support.
 */
interface ChatLineSender {

    boolean supported();

    Runnable prepareDelivery(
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
    );

    static ChatLineSender tryCreatePaper() {
        String spec = System.getProperty("java.specification.version", "1.8");
        if (spec.startsWith("1.")) {
            return null;
        }
        try {
            ChatLineSender sender = (ChatLineSender) Class.forName("com.kasper.chatitems.bukkit.PaperChatBridge")
                    .getDeclaredConstructor()
                    .newInstance();
            return sender.supported() ? sender : null;
        } catch (Throwable ignored) {
            return null;
        }
    }
}
