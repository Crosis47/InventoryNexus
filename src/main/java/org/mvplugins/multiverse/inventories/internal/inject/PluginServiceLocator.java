package org.mvplugins.multiverse.inventories.internal.inject;

import org.bukkit.Server;
import org.bukkit.plugin.PluginManager;
import org.glassfish.hk2.api.DynamicConfigurationService;
import org.glassfish.hk2.api.ServiceLocator;
import org.glassfish.hk2.api.ServiceLocatorFactory;
import org.glassfish.hk2.utilities.DescriptorImpl;
import org.glassfish.hk2.utilities.ServiceLocatorUtilities;
import org.glassfish.hk2.utilities.binding.AbstractBinder;
import org.mvplugins.multiverse.inventories.MultiverseInventories;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.lang.annotation.Annotation;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Objects;

public final class PluginServiceLocator implements AutoCloseable {

    private final ServiceLocator locator;

    public PluginServiceLocator(MultiverseInventories plugin) {
        locator = ServiceLocatorFactory.getInstance().create(plugin.getName());
        try {
            ServiceLocatorUtilities.bind(locator, new AbstractBinder() {
                @Override
                protected void configure() {
                    bind(plugin).to(MultiverseInventories.class);
                    bind(plugin.getServer()).to(Server.class);
                    bind(plugin.getServer().getPluginManager()).to(PluginManager.class);
                }
            });
            loadDescriptors(plugin);
        } catch (IOException | RuntimeException | LinkageError error) {
            close();
            throw new IllegalStateException("Could not initialize InventoryNexus services", error);
        }
    }

    private void loadDescriptors(MultiverseInventories plugin) throws IOException {
        var configuration = locator.getService(DynamicConfigurationService.class).createDynamicConfiguration();
        var stream = Objects.requireNonNull(plugin.getResource("META-INF/hk2-locator/default"), "Missing service descriptors");
        try (var reader = new BufferedReader(new InputStreamReader(stream, StandardCharsets.UTF_8))) {
            var descriptor = new DescriptorImpl();
            while (descriptor.readObject(reader)) {
                configuration.bind(descriptor);
                descriptor = new DescriptorImpl();
            }
        }
        configuration.commit();
    }

    public <T> T getService(Class<T> type, Annotation... qualifiers) {
        return locator.getService(type, qualifiers);
    }

    public <T> void bindInstance(Class<T> type, T instance) {
        ServiceLocatorUtilities.bind(locator, new AbstractBinder() {
            @Override
            protected void configure() {
                bind(instance).to(type);
            }
        });
    }

    public <T> List<T> getAllServices(Class<T> type, Annotation... qualifiers) {
        return locator.getAllServices(type, qualifiers);
    }

    public <T> T getActiveService(Class<T> type) {
        var handle = locator.getServiceHandle(type);
        return handle != null && handle.isActive() ? handle.getService() : null;
    }

    public <T> List<T> getAllActiveServices(Class<T> type) {
        return locator.getAllServiceHandles(type).stream().filter(handle -> handle.isActive())
                .map(handle -> handle.getService()).toList();
    }

    @Override
    public void close() {
        ServiceLocatorFactory.getInstance().destroy(locator);
    }
}
