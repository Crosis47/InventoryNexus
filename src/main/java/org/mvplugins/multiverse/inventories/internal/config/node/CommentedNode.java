package org.mvplugins.multiverse.inventories.internal.config.node;

import org.jetbrains.annotations.NotNull;

public interface CommentedNode extends Node {

    /**
     * Gets the comment of the node.
     *
     * @return The comment of the node.
     */
    @NotNull String[] getComments();
}
