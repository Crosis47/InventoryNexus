package org.mvplugins.multiverse.inventories.mock;

import org.bukkit.Chunk;
import org.bukkit.WorldCreator;
import org.jetbrains.annotations.NotNull;
import org.mockbukkit.mockbukkit.MockBukkit;
import org.mockbukkit.mockbukkit.world.WorldMock;

import java.io.File;
import java.util.concurrent.CompletableFuture;

public class MVWorldMock extends WorldMock {

    private final File worldFolder;

    public MVWorldMock(@NotNull WorldCreator creator) {
        super(creator);
        this.worldFolder = new File(MockBukkit.getMock().getWorldContainer(), getName());
    }

    @Override
    public @NotNull File getWorldFolder() {
        return this.worldFolder;
    }

    @Override
    public CompletableFuture<Chunk> getChunkAtAsync(int x, int z, boolean generate, boolean urgent) {
        return CompletableFuture.completedFuture(getChunkAt(x, z));
    }

    @Override
    public String toString() {
        return "MVWorldMock{'name': '" + this.getName() + "'}";
    }
}
