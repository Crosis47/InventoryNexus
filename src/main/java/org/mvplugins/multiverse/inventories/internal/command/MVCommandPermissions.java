package org.mvplugins.multiverse.inventories.internal.command;

import co.aikar.commands.CommandIssuer;
import org.jvnet.hk2.annotations.Service;

import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.function.Predicate;

@Service
public final class MVCommandPermissions {

    private final Map<String, Predicate<CommandIssuer>> rules = new HashMap<>();

    public void registerPermissionChecker(String id, Predicate<CommandIssuer> checker) {
        rules.put("@" + id.toLowerCase(Locale.ROOT), checker);
    }

    boolean hasPermission(CommandIssuer issuer, String permission) {
        var rule = rules.get(permission);
        return rule == null ? issuer.hasPermission(permission) : rule.test(issuer);
    }
}
