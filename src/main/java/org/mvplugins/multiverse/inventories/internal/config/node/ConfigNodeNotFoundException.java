package org.mvplugins.multiverse.inventories.internal.config.node;

import org.jetbrains.annotations.Nullable;

import org.mvplugins.multiverse.inventories.internal.exceptions.MultiverseException;

import static org.mvplugins.multiverse.inventories.internal.locale.MVCorei18n.CONFIG_NODE_NOTFOUND;
import static org.mvplugins.multiverse.inventories.internal.locale.message.MessageReplacement.replace;

public class ConfigNodeNotFoundException extends MultiverseException {

    public ConfigNodeNotFoundException(@Nullable String nodeName) {
        super(CONFIG_NODE_NOTFOUND.bundle("Config node not found: {node}", replace("{node}").with(nodeName)), null);
    }
}
