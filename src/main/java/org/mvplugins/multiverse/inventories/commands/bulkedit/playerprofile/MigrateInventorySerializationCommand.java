package org.mvplugins.multiverse.inventories.commands.bulkedit.playerprofile;

import org.jvnet.hk2.annotations.Service;
import org.mvplugins.multiverse.inventories.internal.command.MVCommandIssuer;
import org.mvplugins.multiverse.inventories.internal.command.queue.CommandQueueManager;
import org.mvplugins.multiverse.inventories.internal.command.queue.CommandQueuePayload;
import org.mvplugins.multiverse.inventories.internal.locale.message.Message;
import co.aikar.commands.annotation.CommandPermission;
import co.aikar.commands.annotation.Subcommand;
import jakarta.inject.Inject;
import org.jetbrains.annotations.NotNull;
import org.mvplugins.multiverse.inventories.commands.InventoriesCommand;
import org.mvplugins.multiverse.inventories.config.InventoriesConfig;
import org.mvplugins.multiverse.inventories.profile.GlobalProfile;
import org.mvplugins.multiverse.inventories.profile.ProfileDataSource;
import org.mvplugins.multiverse.inventories.profile.key.GlobalProfileKey;
import org.mvplugins.multiverse.inventories.profile.key.ProfileKey;
import org.mvplugins.multiverse.inventories.profile.key.ProfileTypes;
import org.mvplugins.multiverse.inventories.profile.key.ContainerType;
import org.mvplugins.multiverse.inventories.util.MVInvi18n;

import java.util.Arrays;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicLong;

import static org.mvplugins.multiverse.inventories.internal.locale.message.MessageReplacement.replace;

@Service
final class MigrateInventorySerializationCommand extends InventoriesCommand {
    private static final String PERMISSION = "inventorynexus.bulkedit";

    private final CommandQueueManager commandQueueManager;
    private final ProfileDataSource profileDataSource;
    private final InventoriesConfig inventoriesConfig;

    @Inject
    MigrateInventorySerializationCommand(
            @NotNull CommandQueueManager commandQueueManager,
            @NotNull ProfileDataSource profileDataSource,
            @NotNull InventoriesConfig inventoriesConfig
    ) {
        this.commandQueueManager = commandQueueManager;
        this.profileDataSource = profileDataSource;
        this.inventoriesConfig = inventoriesConfig;
    }

    @Subcommand("bulkedit migrate inventory-serialization nbt")
    @CommandPermission(PERMISSION)
    void onNbtCommand(MVCommandIssuer issuer) {
        commandQueueManager.addToQueue(CommandQueuePayload.issuer(issuer, PERMISSION)
                .prompt(Message.of(MVInvi18n.BULKEDIT_PLAYERPROFILE_MIGRATEINVENTORYSERIALIZATION_NBT_CONFIRMPROMPT))
                .action(() -> doMigration(issuer, true)));
    }

    @Subcommand("bulkedit migrate inventory-serialization bukkit")
    @CommandPermission(PERMISSION)
    void onBukkitCommand(MVCommandIssuer issuer) {
        commandQueueManager.addToQueue(CommandQueuePayload.issuer(issuer, PERMISSION)
                .prompt(Message.of(MVInvi18n.BULKEDIT_PLAYERPROFILE_MIGRATEINVENTORYSERIALIZATION_BUKKIT_CONFIRMPROMPT))
                .action(() -> doMigration(issuer, false)));
    }

    private void doMigration(MVCommandIssuer issuer, boolean useByteSerialization) {
        inventoriesConfig.setUseByteSerializationForInventoryData(useByteSerialization);
        inventoriesConfig.save();

        long startTime = System.nanoTime();
        AtomicLong profileCounter = new AtomicLong(0);
        CompletableFuture.allOf(profileDataSource.listGlobalProfileUUIDs()
                        .stream()
                        .map(playerUUID -> profileDataSource.getGlobalProfile(GlobalProfileKey.of(playerUUID, ""))
                                .thenCompose(profile -> run(profile, profileCounter))
                                .exceptionally(throwable -> {
                                    issuer.sendMessage(
                                            MVInvi18n.BULKEDIT_PLAYERPROFILE_MIGRATEINVENTORYSERIALIZATION_PLAYERERROR,
                                            replace("{player}").with(playerUUID),
                                            replace("{error}").with(throwable));
                                    return null;
                                }))
                        .toArray(CompletableFuture[]::new))
                .thenRun(() -> {
                    long timeDuration = (System.nanoTime() - startTime) / 1000000;
                    issuer.sendMessage(MVInvi18n.BULKEDIT_PLAYERPROFILE_MIGRATEINVENTORYSERIALIZATION_UPDATED,
                            replace("{count}").with(profileCounter.get()));
                    issuer.sendMessage(MVInvi18n.BULKEDIT_PLAYERPROFILE_MIGRATEINVENTORYSERIALIZATION_COMPLETED,
                            replace("{milliseconds}").with(timeDuration));
                });
    }

    private CompletableFuture<Void> run(GlobalProfile profile, AtomicLong profileCounter) {
        return CompletableFuture.allOf(Arrays.stream(ContainerType.values())
                .flatMap(containerType -> profileDataSource.listContainerDataNames(containerType).stream()
                        .flatMap(dataName -> ProfileTypes.getTypes().stream()
                                .map(profileType -> profileDataSource.getPlayerProfile(ProfileKey.of(
                                        containerType,
                                        dataName,
                                        profileType,
                                        profile.getPlayerUUID(),
                                        profile.getLastKnownName()
                                )).thenCompose(playerProfile -> {
                                    if (playerProfile.getData().isEmpty()) {
                                        return CompletableFuture.completedFuture(null);
                                    }
                                    profileCounter.incrementAndGet();
                                    return profileDataSource.updatePlayerProfile(playerProfile);
                                }))))
                .toArray(CompletableFuture[]::new));
    }
}
