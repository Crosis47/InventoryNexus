package org.mvplugins.multiverse.inventories.listeners;

import org.jvnet.hk2.annotations.Contract;
import org.mvplugins.multiverse.inventories.internal.dynamiclistener.DynamicListener;

@Contract
public sealed interface MVInvListener extends DynamicListener permits InventoryViewListener, RespawnListener, ShareHandleListener, SilentGrantsListener, SpawnChangeListener {
}
