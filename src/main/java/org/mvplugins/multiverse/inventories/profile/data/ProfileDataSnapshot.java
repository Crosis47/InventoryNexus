package org.mvplugins.multiverse.inventories.profile.data;

import org.bukkit.Location;
import org.bukkit.inventory.ItemStack;
import org.mvplugins.multiverse.inventories.share.Sharable;
import org.mvplugins.multiverse.inventories.share.Sharables;
import org.mvplugins.multiverse.inventories.share.Shares;

import java.util.HashMap;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

public sealed class ProfileDataSnapshot implements Cloneable, ProfileData permits PlayerProfile {

    private Map<Sharable, Object> data;

    public ProfileDataSnapshot() {
        this.data = new HashMap<>(Sharables.all().size(), 1);
    }

    @Override
    public <T> T get(Sharable<T> sharable) {
        return (T) this.data.get(sharable);
    }

    @Override
    public <T> void set(Sharable<T> sharable, T value) {
        this.data.put(sharable, value);
    }

    @Override
    public Map<Sharable, Object> getData() {
        return data;
    }

    @Override
    public void update(ProfileData snapshot) {
        this.data.putAll(snapshot.getData());
    }

    @Override
    public void update(ProfileData snapshot, Shares shares) {
        shares.forEach(sharable -> {
            Object data = snapshot.getData().get(sharable);
            if (data != null) {
                this.data.put(sharable, data);
            }
        });
    }

    @Override
    public boolean isEmpty() {
        return data.isEmpty();
    }

    /** Detaches built-in mutable sharables from working state for an asynchronous write. */
    public ProfileDataSnapshot snapshotForStorage() {
        var snapshot = clone();
        snapshot.data.replaceAll((share, value) -> copyValue(value));
        return snapshot;
    }

    private static Object copyValue(Object value) {
        return switch (value) {
            case ItemStack item -> item.clone();
            case Location location -> location.clone();
            case Object[] array -> {
                Object[] copy = array.clone();
                for (int i = 0; i < copy.length; i++) {
                    copy[i] = copyValue(copy[i]);
                }
                yield copy;
            }
            case Map<?, ?> map -> {
                var copy = new LinkedHashMap<>();
                map.forEach((key, entry) -> copy.put(key, copyValue(entry)));
                yield copy;
            }
            case List<?> list -> {
                var copy = new ArrayList<>(list.size());
                list.forEach(entry -> copy.add(copyValue(entry)));
                yield copy;
            }
            case null, default -> value;
        };
    }

    @Override
    public ProfileDataSnapshot clone() {
        try {
            ProfileDataSnapshot snapshot = (ProfileDataSnapshot) super.clone();
            snapshot.data = new HashMap<>(data);
            return snapshot;
        } catch (CloneNotSupportedException e) {
            throw new RuntimeException(e);
        }
    }
}
