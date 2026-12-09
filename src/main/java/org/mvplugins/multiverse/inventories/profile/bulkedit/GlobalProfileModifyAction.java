package org.mvplugins.multiverse.inventories.profile.bulkedit;

import org.bukkit.Bukkit;
import org.bukkit.command.CommandSender;
import org.mvplugins.multiverse.inventories.MultiverseInventories;
import org.mvplugins.multiverse.inventories.profile.key.GlobalProfileKey;
import org.mvplugins.multiverse.inventories.profile.key.ProfileKey;
import org.mvplugins.multiverse.inventories.share.Sharable;

import java.util.List;
import java.util.concurrent.CompletableFuture;

final class GlobalProfileModifyAction extends BulkEditAction<GlobalProfileKey> {

    private final CommandSender console;
    private final String property;
    private final String value;

    GlobalProfileModifyAction(MultiverseInventories inventories, GlobalProfileKey[] keys, String property, String value) {
        super(inventories, keys);
        this.console = Bukkit.getConsoleSender();
        this.property = property;
        this.value = value;
    }

    @Override
    protected List<GlobalProfileKey> aggregateKeys() {
        return List.of(globalProfileKeys);
    }

    @Override
    protected CompletableFuture<Void> performAction(GlobalProfileKey key) {
        return profileDataSource.modifyGlobalProfile(key, profile -> {
            var modification = profile.getStringPropertyHandle().setPropertyString(console, property, value);
            if (modification.isFailure()) {
                throw new InvalidProperty(modification.getCause());
            }
        });
    }

    @Override
    protected GlobalProfileKey playerKey(GlobalProfileKey key) {
        return key;
    }

    @Override
    protected boolean canAffectLiveState() {
        return false;
    }

    @Override
    protected boolean affects(GlobalProfileKey key, ProfileKey owner, Sharable<?> share) {
        return false;
    }

    static final class InvalidProperty extends RuntimeException {
        InvalidProperty(Throwable cause) {
            super(cause.getMessage(), cause);
        }
    }
}
