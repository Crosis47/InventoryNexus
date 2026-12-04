package org.mvplugins.multiverse.inventories.util;

import org.jetbrains.annotations.ApiStatus;
import org.jvnet.hk2.annotations.Service;

@Service
@ApiStatus.Internal
public class GroupWorldNameValidator {

    @ApiStatus.Internal
    public boolean validateWorldName(String worldName) {
        if (worldName == null || worldName.isBlank()) {
            return false;
        }
        // For the new wildcard and regex support
        if (worldName.contains("*") || worldName.startsWith("r=")) {
            return true;
        }
        return !worldName.equals(".") && !worldName.equals("..")
                && worldName.indexOf('/') < 0 && worldName.indexOf('\\') < 0;
    }
}
