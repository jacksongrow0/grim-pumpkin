package io.github.jacksongrow0.grimpumpkin.grim;

import ac.grim.grimac.player.GrimPlayer;
import ac.grim.grimac.platform.api.player.PlatformInventory;
import ac.grim.grimac.shaded.packetevents.protocol.item.ItemStack;
import ac.grim.grimac.utils.inventory.inventory.MenuType;
import java.util.Arrays;
import java.util.List;

/**
 * A player's inventory as Pumpkin last showed it, which is what Grim asks for when its own model can't follow (a menu
 * it doesn't simulate is open).
 *
 * <p>The relay can't replay the player's clicks: since 1.21.5 a click reports the slots it changed only as hashes.
 * So while Grim's own model is active (nearly always), it is the best answer, and this copy is refreshed from it
 * whenever a menu opens. While Grim's model is off, the copy follows what Pumpkin sends. Slots are numbered as in
 * the player's own inventory menu: 5-8 armor, 9-35 main, 36-44 hotbar, 45 offhand.
 *
 * <p>Written on the session's event loop; read from Grim's threads.
 */
final class ServerInventory implements PlatformInventory {
    private static final int SLOTS = 46, HELMET = 5, CHESTPLATE = 6, LEGGINGS = 7, BOOTS = 8, HOTBAR = 36, OFFHAND = 45;

    private final GrimSession session;
    private final ItemStack[] slots = new ItemStack[SLOTS];
    private volatile int held; // 0-8
    private volatile int containerId; // 0: no menu of the server's open
    private volatile int menuType = -1;
    private volatile int stateId;

    ServerInventory(GrimSession session) {
        this.session = session;
        Arrays.fill(slots, ItemStack.EMPTY);
    }

    private GrimPlayer grim() {
        return session.grimPlayer();
    }

    /** Grim's own model, while it is active. */
    private boolean grimKnows() {
        GrimPlayer grim = grim();
        return grim != null && grim.inventory.isPacketInventoryActive;
    }

    private ItemStack slot(int slot) {
        GrimPlayer grim = grim();
        if (grim != null && grim.inventory.isPacketInventoryActive) {
            return grim.inventory.inventory.getInventoryStorage().getItem(slot);
        }
        synchronized (slots) {
            return slots[slot];
        }
    }

    // ---- From packets ------------------------------------------------------------------------------------------

    /** Copies Grim's model while it is still active: a menu is opening, and Grim may stop following from here. */
    void snapshotFromGrim() {
        GrimPlayer grim = grim();
        if (grim == null || !grim.inventory.isPacketInventoryActive) return;
        var storage = grim.inventory.inventory.getInventoryStorage();
        synchronized (slots) {
            for (int i = 0; i < SLOTS && i < storage.getSize(); i++) slots[i] = storage.getItem(i);
        }
    }

    void windowItems(int windowId, int stateId, List<ItemStack> items) {
        this.stateId = stateId;
        if (windowId != 0) return;
        synchronized (slots) {
            for (int i = 0; i < SLOTS && i < items.size(); i++) slots[i] = items.get(i);
        }
    }

    void setSlot(int windowId, int stateId, int slot, ItemStack item) {
        if (windowId >= 0) this.stateId = stateId;
        if ((windowId == 0 || windowId == -2) && slot >= 0 && slot < SLOTS) {
            synchronized (slots) {
                slots[slot] = item;
            }
        }
    }

    /** Set Player Inventory (1.21.2+) numbers slots as the inventory does: 0-8 hotbar, 36-39 boots to helmet, 40 offhand. */
    void setInventorySlot(int index, ItemStack item) {
        int slot = index < 9 ? HOTBAR + index : index < 36 ? index : index < 40 ? 44 - index : index == 40 ? OFFHAND : -1;
        if (slot < 0) return;
        synchronized (slots) {
            slots[slot] = item;
        }
    }

    /** The creative inventory sets slots outright, in the player menu's numbering. */
    void creativeSet(int slot, ItemStack item) {
        if (slot < 0 || slot >= SLOTS) return;
        synchronized (slots) {
            slots[slot] = item;
        }
    }

    void held(int slot) {
        if (slot >= 0 && slot < 9) held = slot;
    }

    void opened(int containerId, int menuType) {
        snapshotFromGrim();
        this.containerId = containerId;
        this.menuType = menuType;
    }

    void closed() {
        containerId = 0;
        menuType = -1;
    }

    /** The held hotbar slot, 0-8. */
    int held() {
        return held;
    }

    int containerId() {
        return containerId;
    }

    int stateId() {
        return stateId;
    }

    // ---- For Grim (Bukkit's PlayerInventory) -------------------------------------------------------------------

    @Override public ItemStack getItemInHand() { return slot(HOTBAR + held); }
    @Override public ItemStack getItemInOffHand() { return slot(OFFHAND); }
    @Override public ItemStack getHelmet() { return slot(HELMET); }
    @Override public ItemStack getChestplate() { return slot(CHESTPLATE); }
    @Override public ItemStack getLeggings() { return slot(LEGGINGS); }
    @Override public ItemStack getBoots() { return slot(BOOTS); }

    /** Grim passes both numberings; the menu's ({@code vanillaSlot}) is the one kept here. */
    @Override
    public ItemStack getStack(int bukkitSlot, int vanillaSlot) {
        return vanillaSlot >= 0 && vanillaSlot < SLOTS ? slot(vanillaSlot) : ItemStack.EMPTY;
    }

    /** Bukkit's order: 0-8 hotbar, 9-35 main, 36-39 boots to helmet, 40 offhand. */
    @Override
    public ItemStack[] getContents() {
        ItemStack[] contents = new ItemStack[41];
        for (int i = 0; i < 9; i++) contents[i] = slot(HOTBAR + i);
        for (int i = 9; i < 36; i++) contents[i] = slot(i);
        for (int i = 36; i < 40; i++) contents[i] = slot(44 - i);
        contents[40] = slot(OFFHAND);
        return contents;
    }

    /** Bukkit's InventoryType of the open view: Grim only resends inventories it knows how to follow. */
    @Override
    public String getOpenInventoryKey() {
        if (containerId == 0) return "CRAFTING";
        MenuType type = MenuType.getMenuType(menuType);
        return switch (type) {
            case GENERIC_9x1, GENERIC_9x2, GENERIC_9x3, GENERIC_9x4, GENERIC_9x5, GENERIC_9x6 -> "CHEST";
            case GENERIC_3x3 -> "DISPENSER";
            default -> type.name();
        };
    }

    boolean grimModelActive() {
        return grimKnows();
    }

    /** The relay's own copy, whatever Grim's model says. */
    ItemStack[] serverCopy() {
        synchronized (slots) {
            return slots.clone();
        }
    }
}
