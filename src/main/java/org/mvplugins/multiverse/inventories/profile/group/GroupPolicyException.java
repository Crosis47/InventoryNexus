package org.mvplugins.multiverse.inventories.profile.group;

/** A group policy change that could not be applied. */
public final class GroupPolicyException extends IllegalArgumentException {
    public GroupPolicyException(String message) {
        super(message);
    }

    public GroupPolicyException(String message, Throwable cause) {
        super(message, cause);
    }
}
