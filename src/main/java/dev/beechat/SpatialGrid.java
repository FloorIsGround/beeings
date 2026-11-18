package dev.beechat;

import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import net.minecraft.entity.Entity;
import net.minecraft.util.math.ChunkSectionPos;
import net.minecraft.util.math.MathHelper;
import net.minecraft.util.math.Vec3d;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Predicate;

/**
 * Entities bucketed into cubic cells for one sweep, so "who is within r of this bee" only looks at the cells
 * around it instead of every entity near the player. Built from lists the sweep already queried; no world access.
 */
final class SpatialGrid<T extends Entity> {
    private final double cell;
    private final Long2ObjectOpenHashMap<List<T>> cells = new Long2ObjectOpenHashMap<>();

    SpatialGrid(double cell, List<T> entities) {
        this.cell = cell;
        for (T entity : entities) {
            Vec3d pos = entity.getEntityPos();
            cells.computeIfAbsent(key(pos.x, pos.y, pos.z), ignored -> new ArrayList<>(4)).add(entity);
        }
    }

    /**
     * Visits entities within {@code radius} of {@code center} (never {@code self}). The visitor gets the entity and
     * its squared distance and returns false to stop early.
     */
    void forEachNear(Entity self, double radius, Visitor<T> visitor) {
        Vec3d center = self.getEntityPos();
        int minX = cellOf(center.x - radius), maxX = cellOf(center.x + radius);
        int minY = cellOf(center.y - radius), maxY = cellOf(center.y + radius);
        int minZ = cellOf(center.z - radius), maxZ = cellOf(center.z + radius);
        double radiusSquared = radius * radius;
        for (int x = minX; x <= maxX; x++) {
            for (int y = minY; y <= maxY; y++) {
                for (int z = minZ; z <= maxZ; z++) {
                    List<T> bucket = cells.get(ChunkSectionPos.asLong(x, y, z));
                    if (bucket == null) continue;
                    for (T entity : bucket) {
                        if (entity == self) continue;
                        double distance = entity.squaredDistanceTo(center);
                        if (distance <= radiusSquared && !visitor.visit(entity, distance)) return;
                    }
                }
            }
        }
    }

    boolean anyNear(Entity self, double radius, Predicate<T> filter) {
        boolean[] found = {false};
        forEachNear(self, radius, (entity, distance) -> {
            if (filter.test(entity)) found[0] = true;
            return !found[0];
        });
        return found[0];
    }

    private int cellOf(double coordinate) {
        return MathHelper.floor(coordinate / cell);
    }

    private long key(double x, double y, double z) {
        return ChunkSectionPos.asLong(cellOf(x), cellOf(y), cellOf(z));
    }

    @FunctionalInterface
    interface Visitor<T> {
        boolean visit(T entity, double squaredDistance);
    }
}
