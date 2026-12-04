package org.mvplugins.multiverse.inventories.handleshare;

/** An incoming profile could not be loaded before applying any shares. */
public final class ProfileLoadException extends RuntimeException {

    ProfileLoadException(String player, Throwable cause) {
        super("Could not load the incoming profile for " + player, cause);
    }
}
