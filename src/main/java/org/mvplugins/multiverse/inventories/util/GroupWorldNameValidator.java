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
        String normalized = worldName.toLowerCase(java.util.Locale.ROOT);
        if (normalized.startsWith("r=")) {
            try {
                java.util.regex.Pattern.compile(normalized.substring(2));
                return normalized.length() > 2;
            } catch (java.util.regex.PatternSyntaxException invalid) {
                return false;
            }
        }
        if (worldName.contains("*")) {
            return true;
        }
        return !worldName.equals(".") && !worldName.equals("..")
                && worldName.indexOf('/') < 0 && worldName.indexOf('\\') < 0;
    }
}
