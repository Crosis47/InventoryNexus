package org.mvplugins.multiverse.inventories.internal.command;

import co.aikar.commands.CommandHelp;
import co.aikar.commands.CommandIssuer;
import co.aikar.commands.InvalidCommandArgument;
import co.aikar.commands.PaperCommandManager;
import co.aikar.commands.RootCommand;
import jakarta.inject.Inject;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.jvnet.hk2.annotations.Service;
import org.mvplugins.multiverse.inventories.MultiverseInventories;
import org.mvplugins.multiverse.inventories.internal.command.flag.CommandFlagsManager;
import org.mvplugins.multiverse.inventories.internal.locale.PluginLocales;
import org.mvplugins.multiverse.inventories.profile.group.WorldGroupManager;
import org.mvplugins.multiverse.inventories.profile.group.GroupPolicyException;

import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.stream.IntStream;
import java.util.stream.Stream;

@Service
public class MVCommandManager extends PaperCommandManager {

    private final CommandFlagsManager flagsManager;
    private final MVCommandPermissions permissions;

    @Inject
    MVCommandManager(MultiverseInventories plugin, CommandFlagsManager flagsManager, MVCommandPermissions permissions) {
        super(plugin);
        this.flagsManager = flagsManager;
        this.permissions = permissions;
        this.locales = new PluginLocales(this);
        setDefaultExceptionHandler((base, command, issuer, args, failure) -> {
            if (failure instanceof GroupPolicyException rejected) {
                ((MVCommandIssuer) issuer).sendError(rejected.getMessage());
                return true;
            }
            plugin.getLogger().log(java.util.logging.Level.SEVERE,
                    "InventoryNexus command failed: " + command.getCommand(), failure);
            return false;
        }, false);
        getLocales().loadLanguages();
        getLocales().addFileResClassLoader(plugin);
        getLocales().addBundleClassLoader(plugin.getClass().getClassLoader());
        getLocales().addMessageBundles("multiverse-core");
        getLocales().addMessageBundles("inventorynexus");
        enableUnstableAPI("help");
        StringBuilder aliases = new StringBuilder("inventorynexus");
        for (String alias : List.of("in", "mvinv")) {
            if (plugin.getServer().getCommandMap().getCommand(alias) == null) {
                aliases.append('|').append(alias);
            } else {
                plugin.getLogger().warning("The /" + alias + " alias is already in use. Use /inventorynexus.");
            }
        }
        getCommandReplacements().addReplacement("inventorynexus", aliases.toString());
        getCommandContexts().registerIssuerOnlyContext(MVCommandIssuer.class, context -> (MVCommandIssuer) context.getIssuer());
        getCommandContexts().registerIssuerAwareContext(Player.class, context -> {
            if ("issuerOnly".equals(context.getFlagValue("resolve", ""))) {
                if (context.getPlayer() == null) {
                    throw new InvalidCommandArgument("Only players can run this command.");
                }
                return context.getPlayer();
            }
            String name = context.popFirstArg();
            Player player = Bukkit.getPlayerExact(name);
            if (player == null) {
                throw new InvalidCommandArgument("Player is not online: " + name);
            }
            return player;
        });
        getCommandCompletions().registerCompletion("mvworlds", context -> {
            List<String> worlds = Bukkit.getWorlds().stream().map(World::getName).toList();
            if ("both".equals(context.getConfig("scope"))) {
                var groups = plugin.getServiceLocator().getService(WorldGroupManager.class);
                worlds = Stream.concat(worlds.stream(), groups.getGroups().stream()
                        .flatMap(group -> group.getConfigWorlds().stream())
                        .filter(name -> !name.contains("*") && !name.startsWith("r="))).distinct().toList();
            }
            if (context.hasConfig("multiple") && context.getInput().contains(",")) {
                String prefix = context.getInput().substring(0, context.getInput().lastIndexOf(',') + 1);
                return worlds.stream().map(world -> prefix + world).toList();
            }
            return worlds;
        });
        getCommandCompletions().registerCompletion("flags", context ->
                flagsManager.suggest(context.getConfig("groupName"), context.getArgs().toArray(String[]::new)));
        getCommandCompletions().registerStaticCompletion("materials", Arrays.stream(Material.values())
                .filter(material -> !material.name().startsWith("LEGACY_"))
                .filter(Material::isItem).map(material -> material.name().toLowerCase(Locale.ROOT)).toList());
        getCommandCompletions().registerCompletion("range", context -> {
            int limit = Integer.parseInt(context.getConfig("range", "64"));
            return IntStream.rangeClosed(1, limit).mapToObj(Integer::toString).toList();
        });
    }

    public CommandFlagsManager getFlagsManager() {
        return flagsManager;
    }

    public MVCommandPermissions getCommandPermissions() {
        return permissions;
    }

    @Override
    public PluginLocales getLocales() {
        return (PluginLocales) locales;
    }

    @Override
    public boolean hasPermission(CommandIssuer issuer, String permission) {
        return permissions.hasPermission(issuer, permission);
    }

    public void showUsage(CommandHelp help) {
        var entries = help.getHelpEntries();
        if (entries.size() == 1) {
            getHelpFormatter().showDetailedHelp(help, entries.getFirst());
        } else {
            help.showHelp();
        }
    }

    public MVCommandIssuer getConsoleCommandIssuer() {
        return getCommandIssuer(Bukkit.getConsoleSender());
    }

    @Override
    public MVCommandIssuer getCommandIssuer(Object issuer) {
        return new MVCommandIssuer(this, (CommandSender) issuer);
    }

    @Override
    public RootCommand createRootCommand(String command) {
        return new MVRootCommand(this, command);
    }
}
