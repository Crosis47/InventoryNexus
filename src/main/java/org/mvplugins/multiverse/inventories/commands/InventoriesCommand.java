package org.mvplugins.multiverse.inventories.commands;

import org.jvnet.hk2.annotations.Contract;
import org.mvplugins.multiverse.inventories.internal.command.MVCommandManager;
import org.mvplugins.multiverse.inventories.internal.command.MultiverseCommand;
import co.aikar.commands.annotation.CommandAlias;
import org.jetbrains.annotations.NotNull;

/**
 * Base class for all multiverse inventories commands.
 */
@Contract
@CommandAlias("%inventorynexus")
public abstract class InventoriesCommand extends MultiverseCommand {
}
