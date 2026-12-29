package codechicken.enderstorage.storage;

import codechicken.enderstorage.api.AbstractEnderStorage;
import codechicken.enderstorage.api.Frequency;
import codechicken.enderstorage.api.StorageType;
import codechicken.enderstorage.config.EnderStorageConfig;
import codechicken.enderstorage.container.ContainerEnderItemStorage;
import codechicken.enderstorage.manager.EnderStorageManager;
import codechicken.enderstorage.network.EnderStorageNetwork;
import codechicken.lib.inventory.InventoryUtils;
import codechicken.lib.util.ArrayUtils;
import com.mojang.serialization.DataResult;
import com.mojang.serialization.MapCodec;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtOps;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.Container;
import net.minecraft.world.SimpleMenuProvider;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.storage.ValueInput;
import net.minecraft.world.level.storage.ValueOutput;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.List;

public class EnderItemStorage extends AbstractEnderStorage implements Container {

    private static final Logger LOGGER = LoggerFactory.getLogger(EnderItemStorage.class);
    private static final MapCodec<CompoundTag> RAW_ENTRY = MapCodec.assumeMapUnsafe(CompoundTag.CODEC);

    public static final StorageType<EnderItemStorage> TYPE = new StorageType<>("item");

    public static final int[] sizes = new int[] { 9, 27, 54 };

    private int size;
    private ItemStack[] items;
    private int open;
    //Saved entries that can't be read (item of a removed mod, broken data, ...). They are written back as they were.
    private final List<CompoundTag> unreadable = new ArrayList<>();

    public EnderItemStorage(EnderStorageManager manager, Frequency freq) {
        super(manager, freq);
        size = EnderStorageConfig.storageSize;
        items = ArrayUtils.fill(new ItemStack[getContainerSize()], ItemStack.EMPTY);
    }

    @Override
    public void loadFromTag(ValueInput input) {
        List<CompoundTag> entries = input.listOrEmpty("Items", CompoundTag.CODEC).stream().toList();
        size = Math.clamp(input.getIntOr("size", 0), 0, sizes.length - 1);
        //A lost or wrong size must not cost the stacks in the higher slots.
        for (CompoundTag entry : entries) {
            int slot = entry.getIntOr("Slot", -1);
            while (size < sizes.length - 1 && slot >= sizes[size] && slot < sizes[sizes.length - 1]) size++;
        }
        empty();
        unreadable.clear();
        var ops = input.lookup().createSerializationContext(NbtOps.INSTANCE);
        List<ItemStack> homeless = new ArrayList<>();
        List<CompoundTag> homelessEntries = new ArrayList<>();
        String firstError = null;
        for (CompoundTag entry : entries) {
            DataResult<ItemStack> result = ItemStack.CODEC.parse(ops, entry.getCompoundOrEmpty("Item"));
            int quantity = entry.getIntOr("Quantity", 0);
            if (result.isError() || quantity <= 0) {
                if (firstError == null) {
                    firstError = result.error().map(DataResult.Error::message).orElse("no quantity");
                }
                unreadable.add(entry);
                continue;
            }
            ItemStack stack = result.getOrThrow().copyWithCount(quantity);
            int slot = entry.getIntOr("Slot", -1);
            if (slot >= 0 && slot < items.length && items[slot].isEmpty()) {
                items[slot] = stack;
            } else {
                homeless.add(stack);
                homelessEntries.add(entry);
            }
        }
        //Readable stacks without a usable slot go to the first free one, once all others have theirs.
        int free = 0;
        for (int i = 0; i < homeless.size(); i++) {
            while (free < items.length && !items[free].isEmpty()) free++;
            if (free < items.length) {
                items[free] = homeless.get(i);
            } else {
                if (firstError == null) {
                    firstError = "no free slot";
                }
                unreadable.add(homelessEntries.get(i));
            }
        }
        if (!unreadable.isEmpty()) {
            LOGGER.error("EnderStorage: {} of {} stacks of ender chest {} can't be read; they are kept in the save, the others are loaded. First: {}: {}",
                    unreadable.size(), entries.size(), freq, unreadable.getFirst(), firstError);
        }
        if (size != EnderStorageConfig.storageSize) {
            alignSize();
        }
    }

    @Override
    public void saveToTag(ValueOutput output) {
        if (size != EnderStorageConfig.storageSize && open == 0) {
            alignSize();
        }
        output.putByte("size", (byte) size);

        //The unreadable entries come first: a version that doesn't know them reads them as empty slots, which the stacks after them fill again.
        var children = output.childrenList("Items");
        for (CompoundTag entry : unreadable) {
            children.addChild().store(RAW_ENTRY, entry);
        }
        for (int i = 0; i < items.length; i++) {
            ItemStack stack = items[i];
            if (stack.isEmpty()) continue;

            var child = children.addChild();
            child.putInt("Slot", i);
            child.store("Item", ItemStack.CODEC, stack.copyWithCount(1));
            child.putInt("Quantity", Math.min(stack.getCount(), 64));
        }
    }

    private void alignSize() {
        if (EnderStorageConfig.storageSize > size) {
            ItemStack[] newItems = ArrayUtils.fill(new ItemStack[sizes[EnderStorageConfig.storageSize]], ItemStack.EMPTY);
            System.arraycopy(items, 0, newItems, 0, items.length);
            items = newItems;
            size = EnderStorageConfig.storageSize;
            setChanged();
        } else {
            int numStacks = 0;
            for (ItemStack item : items) {
                if (!item.isEmpty()) {
                    numStacks++;
                }
            }

            if (numStacks <= sizes[EnderStorageConfig.storageSize]) {
                ItemStack[] newItems = ArrayUtils.fill(new ItemStack[sizes[EnderStorageConfig.storageSize]], ItemStack.EMPTY);
                int copyTo = 0;
                for (ItemStack item : items) {
                    if (!item.isEmpty()) {
                        newItems[copyTo] = item;
                        copyTo++;
                    }
                }
                items = newItems;
                size = EnderStorageConfig.storageSize;
                setChanged();
            }
        }
    }

    @Override
    public String type() {
        return "item";
    }

    public ItemStack getItem(int slot) {
        synchronized (this) {
            return items[slot];
        }
    }

    public ItemStack removeItemNoUpdate(int slot) {
        synchronized (this) {
            return InventoryUtils.removeStackFromSlot(this, slot);
        }
    }

    public void setItem(int slot, ItemStack stack) {
        synchronized (this) {
            items[slot] = stack;
            setChanged();
        }
    }

    public void openInventory() {
        if (manager.client) {
            return;
        }

        synchronized (this) {
            open++;
            if (open == 1) {
                EnderStorageNetwork.sendOpenUpdateTo(null, freq, true);
            }
        }
    }

    public void closeInventory() {
        if (manager.client) {
            return;
        }

        synchronized (this) {
            open--;
            if (open == 0) {
                EnderStorageNetwork.sendOpenUpdateTo(null, freq, false);
            }
        }
    }

    public int getNumOpen() {
        return open;
    }

    @Override
    public int getContainerSize() {
        return sizes[size];
    }

    @Override
    public boolean isEmpty() {
        return ArrayUtils.count(items, (stack -> !stack.isEmpty())) <= 0;
    }

    public ItemStack removeItem(int slot, int size) {
        synchronized (this) {
            return InventoryUtils.decrStackSize(this, slot, size);
        }
    }

    @Override
    public int getMaxStackSize() {
        return 64;
    }

    @Override
    public void setChanged() {
        setDirty();
    }

    @Override
    public boolean stillValid(Player var1) {
        return true;
    }

    public void empty() {
        items = new ItemStack[getContainerSize()];
        ArrayUtils.fill(items, ItemStack.EMPTY);
    }

    public void openContainer(ServerPlayer player, Component title) {
        player.openMenu(new SimpleMenuProvider((id, inv, p) -> new ContainerEnderItemStorage(id, inv, EnderItemStorage.this), title),
                packet -> {
                    packet.cc$writeWithRegistryCodec(Frequency.STREAM_CODEC, freq);
                    packet.writeByte(size);
                });
    }

    public void handleContainerPacket(RegistryFriendlyByteBuf packet) {
        size = packet.readByte();
        empty();
    }

    public int getSize() {
        return size;
    }

    public int openCount() {
        return open;
    }

    public void setClientOpen(int i) {
        if (manager.client) {
            open = i;
        }
    }

    @Override
    public boolean canPlaceItem(int slot, ItemStack stack) {
        return true;
    }

    @Override
    public void clearContent() {
    }
}
