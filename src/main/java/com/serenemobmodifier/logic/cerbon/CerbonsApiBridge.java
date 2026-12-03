package com.serenemobmodifier.logic.cerbon;

import com.serenemobmodifier.SereneMobModifier;
import net.minecraft.world.entity.EntityDimensions;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Robust reflection bridge to CerbonsAPI (used by Myths of the Sea for
 * Leviathan, Kraken, Abaia, Bake Kujira, etc.).
 * Directly scales CerbonsAPI's internal EntityBounds, EntityPart hierarchy,
 * hierarchical local offsets,
 * dynamic pivot offsets, and rebuilds CompoundOrientedBox segments every tick.
 */
public class CerbonsApiBridge {

    public record CerbonsSegment(String name, boolean isHead, Vec3 center, Vec3 halfExtents, Vec3[] corners,
            AABB tightBox) {
    }

    private record CachedSegments(long gameTime, List<CerbonsSegment> segments) {}

    private static boolean initialized = false;
    private static boolean available = false;

    // Reflection handles
    private static Class<?> multipartAwareEntityClass;
    private static Method getBoundsMethod;
    private static Method setNextDamagedPartMethod;

    private static Class<?> entityBoundsClass;
    private static Field partMapField;
    private static Field overrideBoxField;
    private static Method raycastMethod;
    private static Method getBoxMethod;

    private static Class<?> entityPartClass;
    private static Field boxField;
    private static Field offXField;
    private static Field offYField;
    private static Field offZField;
    private static Field xField;
    private static Field yField;
    private static Field zField;
    private static Field parentField;
    private static Field pxField;
    private static Field pyField;
    private static Field pzField;
    private static Field changedField;
    private static Method getPartBoxMethod;

    private static Class<?> mutableBoxClass;
    private static Field mutableBoxBoxField;

    private static Class<?> orientedBoxClass;
    private static Method getCenterMethod;
    private static Method getHalfExtentsMethod;
    private static Method getMatrixMethod;

    private static Class<?> matrix3dClass;
    private static Field m00Field, m01Field, m02Field;
    private static Field m10Field, m11Field, m12Field;
    private static Field m20Field, m21Field, m22Field;

    // Synchronized caches shared across client/server threads in singleplayer to prevent compounding across ticks
    private static final Map<Object, AABB> BASE_PART_BOXES = Collections.synchronizedMap(new WeakHashMap<>());
    private static final Map<Object, Vec3> BASE_PART_OFFSETS = Collections.synchronizedMap(new WeakHashMap<>());
    private static final Map<Object, Vec3> BASE_PART_PIVOTS = Collections.synchronizedMap(new WeakHashMap<>());
    private static final Map<Object, Vec3> LAST_SCALED_PIVOTS = Collections.synchronizedMap(new WeakHashMap<>());
    private static final Map<LivingEntity, Float> LAST_SCALED_ENTITY = Collections.synchronizedMap(new WeakHashMap<>());
    private static final Map<LivingEntity, CachedSegments> SEGMENT_CACHE = Collections.synchronizedMap(new WeakHashMap<>());
    private static final Map<Class<?>, Boolean> CLASS_AWARE_CACHE = new ConcurrentHashMap<>();

    public static void clearCaches() {
        BASE_PART_BOXES.clear();
        BASE_PART_OFFSETS.clear();
        BASE_PART_PIVOTS.clear();
        LAST_SCALED_PIVOTS.clear();
        LAST_SCALED_ENTITY.clear();
        SEGMENT_CACHE.clear();
    }

    private static synchronized void init() {
        if (initialized)
            return;
        initialized = true;
        try {
            multipartAwareEntityClass = Class
                    .forName("com.cerbon.cerbons_api.api.multipart_entities.entity.MultipartAwareEntity");
            getBoundsMethod = multipartAwareEntityClass.getMethod("getBounds");
            setNextDamagedPartMethod = multipartAwareEntityClass.getMethod("setNextDamagedPart", String.class);

            entityBoundsClass = Class.forName("com.cerbon.cerbons_api.api.multipart_entities.entity.EntityBounds");
            partMapField = entityBoundsClass.getDeclaredField("partMap");
            partMapField.setAccessible(true);
            overrideBoxField = entityBoundsClass.getDeclaredField("overrideBox");
            overrideBoxField.setAccessible(true);
            raycastMethod = entityBoundsClass.getMethod("raycast", Vec3.class, Vec3.class);
            getBoxMethod = entityBoundsClass.getMethod("getBox", AABB.class);

            entityPartClass = Class.forName("com.cerbon.cerbons_api.api.multipart_entities.entity.EntityPart");
            boxField = entityPartClass.getDeclaredField("box");
            boxField.setAccessible(true);
            offXField = entityPartClass.getDeclaredField("offX");
            offXField.setAccessible(true);
            offYField = entityPartClass.getDeclaredField("offY");
            offYField.setAccessible(true);
            offZField = entityPartClass.getDeclaredField("offZ");
            offZField.setAccessible(true);
            xField = entityPartClass.getDeclaredField("x");
            xField.setAccessible(true);
            yField = entityPartClass.getDeclaredField("y");
            yField.setAccessible(true);
            zField = entityPartClass.getDeclaredField("z");
            zField.setAccessible(true);
            parentField = entityPartClass.getDeclaredField("parent");
            parentField.setAccessible(true);
            pxField = entityPartClass.getDeclaredField("px");
            pxField.setAccessible(true);
            pyField = entityPartClass.getDeclaredField("py");
            pyField.setAccessible(true);
            pzField = entityPartClass.getDeclaredField("pz");
            pzField.setAccessible(true);
            changedField = entityPartClass.getDeclaredField("changed");
            changedField.setAccessible(true);
            getPartBoxMethod = entityPartClass.getMethod("getBox");

            mutableBoxClass = Class.forName("com.cerbon.cerbons_api.api.multipart_entities.entity.MutableBox");
            mutableBoxBoxField = mutableBoxClass.getDeclaredField("box");
            mutableBoxBoxField.setAccessible(true);

            orientedBoxClass = Class.forName("com.cerbon.cerbons_api.api.multipart_entities.util.OrientedBox");
            getCenterMethod = orientedBoxClass.getMethod("getCenter");
            getHalfExtentsMethod = orientedBoxClass.getMethod("getHalfExtents");
            getMatrixMethod = orientedBoxClass.getMethod("getMatrix");

            matrix3dClass = Class.forName("com.cerbon.cerbons_api.api.multipart_entities.util.Matrix3d");
            m00Field = matrix3dClass.getField("m00");
            m01Field = matrix3dClass.getField("m01");
            m02Field = matrix3dClass.getField("m02");
            m10Field = matrix3dClass.getField("m10");
            m11Field = matrix3dClass.getField("m11");
            m12Field = matrix3dClass.getField("m12");
            m20Field = matrix3dClass.getField("m20");
            m21Field = matrix3dClass.getField("m21");
            m22Field = matrix3dClass.getField("m22");

            available = true;
            SereneMobModifier.LOGGER
                    .info("[SereneMobModifier] Successfully linked CerbonsAPI multipart reflection bridge.");
        } catch (ClassNotFoundException e) {
            available = false;
            SereneMobModifier.LOGGER.debug("[SereneMobModifier] CerbonsAPI not installed; multipart bridge inactive.");
        } catch (Throwable t) {
            available = false;
            SereneMobModifier.LOGGER.warn("[SereneMobModifier] Failed to link CerbonsAPI multipart reflection bridge",
                    t);
        }
    }

    public static boolean isCerbonsMultipart(LivingEntity entity) {
        if (!initialized)
            init();
        if (!available || entity == null)
            return false;
        return CLASS_AWARE_CACHE.computeIfAbsent(entity.getClass(), clazz -> {
            try {
                return multipartAwareEntityClass.isAssignableFrom(clazz);
            } catch (Throwable t) {
                return false;
            }
        });
    }

    /** Cheap check used by SpineSegmentManager without building 3D oriented corner arrays every tick. */
    public static boolean hasLiveParts(LivingEntity entity) {
        if (!isCerbonsMultipart(entity)) return false;
        try {
            Object bounds = getBoundsMethod.invoke(entity);
            if (bounds == null) return false;
            Object partMapObj = partMapField.get(bounds);
            return partMapObj instanceof Map<?, ?> partMap && !partMap.isEmpty();
        } catch (Throwable ignored) {
            return false;
        }
    }

    /**
     * Scales CerbonsAPI's internal EntityPart local boxes, hierarchical offsets,
     * and pivot offsets, while keeping the physics/fluid collision box compact so
     * Entity.move(), checkInsideBlocks(), and Sable ship collisions stay fast.
     */
    public static void scaleEntityBounds(LivingEntity entity, float scale) {
        if (!isCerbonsMultipart(entity))
            return;

        // Disable frustum culling so giant scaled multipart models never pop out when their root is off-screen.
        entity.noCulling = true;
        // Always invalidate any pre-move segment snapshot captured earlier in this tick.
        SEGMENT_CACHE.remove(entity);

        Float prevScale = LAST_SCALED_ENTITY.get(entity);
        if (Math.abs(scale - 1.0F) <= 0.001F && (prevScale == null || Math.abs(prevScale - 1.0F) <= 0.001F)) {
            return;
        }
        LAST_SCALED_ENTITY.put(entity, scale);

        try {
            Object bounds = getBoundsMethod.invoke(entity);
            if (bounds == null)
                return;

            Object partMapObj = partMapField.get(bounds);
            if (!(partMapObj instanceof Map<?, ?> partMap))
                return;

            for (Map.Entry<?, ?> entry : partMap.entrySet()) {
                Object part = entry.getValue();
                if (part == null)
                    continue;

                Object parent = parentField != null ? parentField.get(part) : null;
                boolean isChild = (parent != null);

                // 1. Scale local segment box AABB
                AABB baseBox = BASE_PART_BOXES.computeIfAbsent(part, p -> {
                    try {
                        return (AABB) boxField.get(p);
                    } catch (Exception e) {
                        return new AABB(-1, -1, -1, 1, 1, 1);
                    }
                });

                if (baseBox.getXsize() > 0.01 || baseBox.getYsize() > 0.01 || baseBox.getZsize() > 0.01) {
                    AABB scaledBox = new AABB(
                            baseBox.minX * scale, baseBox.minY * scale, baseBox.minZ * scale,
                            baseBox.maxX * scale, baseBox.maxY * scale, baseBox.maxZ * scale);
                    boxField.set(part, scaledBox);
                }

                // 2. Scale hierarchical offsets (offX, offY, offZ) and local coordinates (x, y, z)
                // for CHILD parts. The root part holds world coordinates (entity.getX, etc.) which must NOT be scaled!
                if (isChild) {
                    Vec3 baseOff = BASE_PART_OFFSETS.computeIfAbsent(part, p -> {
                        try {
                            return new Vec3(offXField.getDouble(p), offYField.getDouble(p), offZField.getDouble(p));
                        } catch (Exception e) {
                            return Vec3.ZERO;
                        }
                    });
                    double scaledOffX = baseOff.x * scale;
                    double scaledOffY = baseOff.y * scale;
                    double scaledOffZ = baseOff.z * scale;

                    offXField.setDouble(part, scaledOffX);
                    offYField.setDouble(part, scaledOffY);
                    offZField.setDouble(part, scaledOffZ);

                    if (xField != null) xField.setDouble(part, scaledOffX);
                    if (yField != null) yField.setDouble(part, scaledOffY);
                    if (zField != null) zField.setDouble(part, scaledOffZ);
                }

                // 3. Scale dynamic pivot offset (px, py, pz) using base/last-scaled tracking so non-zero
                // px/py never compound across ticks and scale < 1.0 works identically to scale > 1.0.
                double curPx = pxField.getDouble(part);
                double curPy = pyField.getDouble(part);
                double curPz = pzField.getDouble(part);
                Vec3 basePivot = BASE_PART_PIVOTS.get(part);
                Vec3 lastScaled = LAST_SCALED_PIVOTS.get(part);
                if (basePivot == null || lastScaled == null
                        || Math.abs(curPx - lastScaled.x) > 1e-4
                        || Math.abs(curPy - lastScaled.y) > 1e-4
                        || Math.abs(curPz - lastScaled.z) > 1e-4) {
                    basePivot = new Vec3(curPx, curPy, curPz);
                    BASE_PART_PIVOTS.put(part, basePivot);
                }
                Vec3 scaledPivot = new Vec3(basePivot.x * scale, basePivot.y * scale, basePivot.z * scale);
                pxField.setDouble(part, scaledPivot.x);
                pyField.setDouble(part, scaledPivot.y);
                pzField.setDouble(part, scaledPivot.z);
                LAST_SCALED_PIVOTS.put(part, scaledPivot);

                // Mark part changed so EntityBounds recomputes its OrientedBox cache
                changedField.setBoolean(part, true);
            }

            SEGMENT_CACHE.remove(entity);

            // 4. Keep the outer broad-phase AABB compact (capped to 6x5x6 around the root) so vanilla
            //    move/fluid/inside-block loops and Sable ship collisions never scan 50x25x50 = 60,000+ blocks/tick.
            //    Outer segment hits are handled via tracked segment raycasts in KeyBindings & EntitySpawnHandler.
            EntityDimensions dims = entity.getDimensions(entity.getPose());
            float boxW = Math.min(Math.max(dims.width(), 1.5f), 6.0f);
            float boxH = Math.min(Math.max(dims.height(), 1.5f), 5.0f);
            AABB compactBox = EntityDimensions.scalable(boxW, boxH).makeBoundingBox(entity.position());
            Object overrideBox = overrideBoxField.get(bounds);
            if (overrideBox != null) {
                mutableBoxBoxField.set(overrideBox, compactBox);
            }

            // 5. Rebuild CompoundOrientedBox with scaled OrientedBoxes and compact collision AABB
            Object compoundBox = getBoxMethod.invoke(bounds, compactBox);
            if (compoundBox instanceof AABB scaledCompoundAABB) {
                entity.setBoundingBox(scaledCompoundAABB);
            }

        } catch (Throwable t) {
            SereneMobModifier.LOGGER.error("[SereneMobModifier] Error scaling CerbonsAPI bounds for entity "
                    + entity.getType().getDescriptionId(), t);
        }
    }

    /**
     * Extracts all live oriented segments with their exact 3D world corners and
     * tight world AABBs.
     */
    public static List<CerbonsSegment> getSegments(LivingEntity entity) {
        if (!isCerbonsMultipart(entity))
            return Collections.emptyList();

        long now = entity.level() != null ? entity.level().getGameTime() : Long.MIN_VALUE;
        CachedSegments cached = SEGMENT_CACHE.get(entity);
        if (cached != null && cached.gameTime() == now) {
            return cached.segments();
        }

        List<CerbonsSegment> list = new ArrayList<>();

        try {
            Object bounds = getBoundsMethod.invoke(entity);
            if (bounds == null)
                return list;

            Object partMapObj = partMapField.get(bounds);
            if (!(partMapObj instanceof Map<?, ?> partMap))
                return list;

            for (Map.Entry<?, ?> entry : partMap.entrySet()) {
                String name = String.valueOf(entry.getKey());
                if ("rootYaw".equalsIgnoreCase(name))
                    continue;

                Object part = entry.getValue();
                if (part == null)
                    continue;

                Object orientedBox = getPartBoxMethod.invoke(part);
                if (orientedBox == null)
                    continue;

                Vec3 center = (Vec3) getCenterMethod.invoke(orientedBox);
                Vec3 halfExtents = (Vec3) getHalfExtentsMethod.invoke(orientedBox);
                if (center == null || halfExtents == null || halfExtents.lengthSqr() < 1e-4)
                    continue;

                Object matrix = getMatrixMethod.invoke(orientedBox);
                if (matrix == null)
                    continue;

                // Read matrix once per part (9 reflection calls instead of 72).
                double m00 = m00Field.getDouble(matrix);
                double m01 = m01Field.getDouble(matrix);
                double m02 = m02Field.getDouble(matrix);
                double m10 = m10Field.getDouble(matrix);
                double m11 = m11Field.getDouble(matrix);
                double m12 = m12Field.getDouble(matrix);
                double m20 = m20Field.getDouble(matrix);
                double m21 = m21Field.getDouble(matrix);
                double m22 = m22Field.getDouble(matrix);

                // Compute 8 rotated 3D corners in world space
                Vec3[] corners = new Vec3[8];
                int idx = 0;
                double minX = Double.POSITIVE_INFINITY, minY = Double.POSITIVE_INFINITY,
                        minZ = Double.POSITIVE_INFINITY;
                double maxX = Double.NEGATIVE_INFINITY, maxY = Double.NEGATIVE_INFINITY,
                        maxZ = Double.NEGATIVE_INFINITY;

                for (int sx = -1; sx <= 1; sx += 2) {
                    double lx = sx * halfExtents.x;
                    for (int sy = -1; sy <= 1; sy += 2) {
                        double ly = sy * halfExtents.y;
                        for (int sz = -1; sz <= 1; sz += 2) {
                            double lz = sz * halfExtents.z;
                            Vec3 worldCorner = new Vec3(
                                    center.x + m00 * lx + m01 * ly + m02 * lz,
                                    center.y + m10 * lx + m11 * ly + m12 * lz,
                                    center.z + m20 * lx + m21 * ly + m22 * lz);
                            corners[idx++] = worldCorner;

                            if (worldCorner.x < minX)
                                minX = worldCorner.x;
                            if (worldCorner.y < minY)
                                minY = worldCorner.y;
                            if (worldCorner.z < minZ)
                                minZ = worldCorner.z;
                            if (worldCorner.x > maxX)
                                maxX = worldCorner.x;
                            if (worldCorner.y > maxY)
                                maxY = worldCorner.y;
                            if (worldCorner.z > maxZ)
                                maxZ = worldCorner.z;
                        }
                    }
                }

                AABB tightBox = new AABB(minX, minY, minZ, maxX, maxY, maxZ);
                boolean isHead = "head".equalsIgnoreCase(name) || name.toLowerCase(Locale.ROOT).contains("head");
                list.add(new CerbonsSegment(name, isHead, center, halfExtents, corners, tightBox));
            }
        } catch (Throwable t) {
            SereneMobModifier.LOGGER.error("[SereneMobModifier] Error extracting CerbonsAPI segments for "
                    + entity.getType().getDescriptionId(), t);
        }

        SEGMENT_CACHE.put(entity, new CachedSegments(now, list));
        return list;
    }

    /**
     * Extracts the live tight physical AABBs of all CerbonsAPI segments.
     */
    public static List<AABB> getCerbonsPartBoxes(LivingEntity entity) {
        List<AABB> result = new ArrayList<>();
        for (CerbonsSegment seg : getSegments(entity)) {
            result.add(seg.tightBox());
        }
        return result;
    }

    /**
     * Raycasts against CerbonsAPI's scaled EntityBounds and sets the damaged part
     * if hit.
     */
    public static boolean checkRaycastHit(LivingEntity entity, Vec3 from, Vec3 to) {
        if (!isCerbonsMultipart(entity))
            return false;

        try {
            Object bounds = getBoundsMethod.invoke(entity);
            if (bounds == null)
                return false;

            Object hitPart = raycastMethod.invoke(bounds, from, to);
            if (hitPart instanceof String partName && !partName.isEmpty()) {
                setNextDamagedPartMethod.invoke(entity, partName);
                return true;
            }
        } catch (Throwable ignored) {
        }

        return false;
    }

    /**
     * Diagnostic helper for /mobmodifier inspect to return all CerbonsAPI parts and
     * their status.
     */
    public static List<String> getCerbonsPartDetails(LivingEntity entity) {
        List<String> list = new ArrayList<>();
        for (CerbonsSegment seg : getSegments(entity)) {
            AABB b = seg.tightBox();
            list.add(String.format(Locale.ROOT, "%s (%s): center=(%.1f, %.1f, %.1f), size=%.1fx%.1fx%.1f",
                    seg.name(), seg.isHead() ? "Head" : "Body",
                    seg.center().x, seg.center().y, seg.center().z,
                    b.getXsize(), b.getYsize(), b.getZsize()));
        }
        return list;
    }
}
