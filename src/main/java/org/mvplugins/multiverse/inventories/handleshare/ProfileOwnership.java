package org.mvplugins.multiverse.inventories.handleshare;

import jakarta.inject.Inject;
import org.jvnet.hk2.annotations.Service;
import org.mvplugins.multiverse.inventories.config.InventoriesConfig;
import org.mvplugins.multiverse.inventories.profile.group.WorldGroupManager;
import org.mvplugins.multiverse.inventories.profile.key.ContainerType;
import org.mvplugins.multiverse.inventories.profile.key.ProfileKey;
import org.mvplugins.multiverse.inventories.profile.key.ProfileTypes;
import org.mvplugins.multiverse.inventories.share.Sharable;
import org.mvplugins.multiverse.inventories.share.Sharables;
import org.mvplugins.multiverse.inventories.share.Shares;

import java.util.List;
import java.util.Locale;

/** Applies the mode policy after the existing world or world-group owner has been selected. */
@Service
public final class ProfileOwnership {

    private final InventoriesConfig config;
    private final WorldGroupManager groups;

    @Inject
    ProfileOwnership(InventoriesConfig config, WorldGroupManager groups) {
        this.config = config;
        this.groups = groups;
    }

    public ProfileKey resolve(ProfileKey requested, Sharable<?> sharable) {
        return sharedInAllModes(requested).contains(sharable) ? requested.forProfileType(ProfileTypes.getDefault()) : requested;
    }

    Shares sharedInAllModes(ProfileKey owner) {
        if (!config.getEnableGamemodeShareHandling()) {
            return Sharables.noneOf();
        }
        return resolveRules(rulesFor(owner));
    }

    private List<String> rulesFor(ProfileKey owner) {
        if (owner.getContainerType() == ContainerType.GROUP) {
            var group = groups.getGroup(owner.getDataName());
            if (group != null && group.getGamemodeShares().isPresent()) {
                return group.getGamemodeShares().orElseThrow();
            }
        }
        return config.getGamemodeShares();
    }

    static Shares resolveRules(List<String> rules) {
        Shares included = Sharables.noneOf();
        Shares excluded = Sharables.noneOf();
        for (String rule : rules) {
            String name = rule.strip().toLowerCase(Locale.ROOT);
            boolean negative = name.startsWith("-");
            if (negative) {
                name = name.substring(1);
            }
            Shares matches = switch (name) {
                case "all", "*", "everything" -> Sharables.all();
                default -> Sharables.lookup(name);
            };
            if (matches != null) {
                (negative ? excluded : included).addAll(matches);
            }
        }
        included.removeAll(excluded);
        included.retainAll(Sharables.enabled());
        return included;
    }
}
