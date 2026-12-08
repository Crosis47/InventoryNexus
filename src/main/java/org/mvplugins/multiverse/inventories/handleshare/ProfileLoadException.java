package org.mvplugins.multiverse.inventories.handleshare;

/** A profile transition could not be completed safely. */
public final class ProfileLoadException extends RuntimeException {

    ProfileLoadException(String player, Throwable cause) {
        super("Could not complete the profile transition for " + player, cause);
    }
}
