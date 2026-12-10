package org.mvplugins.multiverse.inventories.handleshare;

import jakarta.inject.Inject;
import org.bukkit.GameMode;
import org.bukkit.OfflinePlayer;
import org.bukkit.entity.Player;
import org.jvnet.hk2.annotations.Service;
import org.mvplugins.multiverse.inventories.config.InventoriesConfig;
import org.mvplugins.multiverse.inventories.profile.group.WorldGroupManager;
import org.mvplugins.multiverse.inventories.profile.group.WorldGroup;
import org.mvplugins.multiverse.inventories.profile.key.ContainerType;
import org.mvplugins.multiverse.inventories.profile.key.ProfileKey;
import org.mvplugins.multiverse.inventories.profile.key.ProfileType;
import org.mvplugins.multiverse.inventories.profile.key.ProfileTypes;
import org.mvplugins.multiverse.inventories.share.Sharable;
import org.mvplugins.multiverse.inventories.share.Sharables;
import org.mvplugins.multiverse.inventories.share.Shares;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Function;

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
        Shares shares = matchRules(rules);
        shares.retainAll(Sharables.enabled());
        return shares;
    }

    private static Shares matchRules(List<String> rules) {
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
        return included;
    }

    public Policy policy() {
        return new Policy(config.ownerSettings(), groups::getGroupsForWorld);
    }

    public record Settings(boolean separateModes, List<String> modeShares, boolean defaultUngrouped,
                           boolean ungroupedOptionals, Shares optionalShares, boolean mirrorWorld) {
        public ProfileType type(GameMode mode) {
            return separateModes ? ProfileTypes.forGameMode(mode) : ProfileTypes.getDefault();
        }
    }

    /** Resolves the same ordered read and write routes for sessions and candidate policies. */
    public record Policy(Settings settings, Function<String, List<WorldGroup>> groups) {
        public List<PersistingProfile> profiles(Player player, String world, ProfileType type, boolean writing) {
            return profiles((OfflinePlayer) player, world, type, writing);
        }

        public List<PersistingProfile> profiles(OfflinePlayer player, String world, ProfileType type, boolean writing) {
            var worldGroups = groups.apply(world);
            var enabled = Sharables.standardOf();
            enabled.addAll(settings.optionalShares());
            var fallback = worldGroups.isEmpty() && !settings.ungroupedOptionals() ? Sharables.standardOf() : enabled;
            var remaining = Sharables.fromShares(fallback);
            var profiles = new ArrayList<PersistingProfile>();
            for (var group : worldGroups) {
                var shares = group.applicableShares(settings.optionalShares());
                var rules = group.getGamemodeShares().orElse(settings.modeShares());
                route(profiles, ProfileKey.of(ContainerType.GROUP, group.getName(), type, player), shares, rules);
                remaining.removeAll(shares);
                remaining.removeAll(group.getDisabledShares());
            }
            route(profiles, ProfileKey.of(ContainerType.WORLD, world, type, player),
                    writing && settings.mirrorWorld() ? fallback : remaining, settings.modeShares());
            return profiles;
        }

        private void route(List<PersistingProfile> profiles, ProfileKey key, Shares shares, List<String> rules) {
            var separate = Sharables.fromShares(shares);
            if (settings.separateModes() && !key.getProfileType().equals(ProfileTypes.getDefault())) {
                var common = matchRules(rules);
                common.retainAll(separate);
                separate.removeAll(common);
                if (!common.isEmpty()) {
                    profiles.add(new PersistingProfile(common, key.forProfileType(ProfileTypes.getDefault())));
                }
            }
            if (!separate.isEmpty()) {
                profiles.add(new PersistingProfile(separate, key));
            }
        }

        public Map<Sharable<?>, List<ProfileKey>> owners(Player player, String world, GameMode mode, boolean writing) {
            return owners(player, world, settings.type(mode), writing);
        }

        public Map<Sharable<?>, List<ProfileKey>> owners(Player player, String world, ProfileType type, boolean writing) {
            var owners = new LinkedHashMap<Sharable<?>, List<ProfileKey>>();
            for (var profile : profiles(player, world, type, writing)) {
                profile.getShares().forEach(share -> owners.computeIfAbsent(share, ignored -> new ArrayList<>())
                        .add(profile.getProfileKey()));
            }
            return owners;
        }
    }
}
