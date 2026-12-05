package com.github.mikumiku.addon.util;

import com.github.mikumiku.addon.BaseModule;
import net.minecraft.block.*;
import net.minecraft.client.MinecraftClient;
import net.minecraft.entity.Entity;
import net.minecraft.entity.ExperienceOrbEntity;
import net.minecraft.entity.ItemEntity;
import net.minecraft.entity.decoration.ArmorStandEntity;
import net.minecraft.entity.decoration.EndCrystalEntity;
import net.minecraft.entity.projectile.ArrowEntity;
import net.minecraft.entity.projectile.thrown.ExperienceBottleEntity;
import net.minecraft.item.Item;
import net.minecraft.network.packet.c2s.play.HandSwingC2SPacket;
import net.minecraft.network.packet.c2s.play.PlayerInteractBlockC2SPacket;
import net.minecraft.util.ActionResult;
import net.minecraft.util.Hand;
import net.minecraft.util.hit.BlockHitResult;
import net.minecraft.util.hit.HitResult;
import net.minecraft.util.math.*;
import net.minecraft.world.RaycastContext;

import java.util.*;

/**
 * Baritone 工具类，提供方块放置、交互和实体检测等功能
 * <p>
 * 通常
 * 放置范围最大为5
 * 挖掘范围最大为6
 *
 * @author MikuMiku
 */
public class BaritoneUtilLite {

    // ==================== 常量区 ====================

    public static final MinecraftClient mc = MinecraftClient.getInstance();


    /**
     * 需要潜行才能交互的方块列表
     */
    public static final List<Block> SNEAK_BLOCKS = Arrays.asList(
        Blocks.ENDER_CHEST,
        Blocks.CHEST,
        Blocks.TRAPPED_CHEST,
        Blocks.CRAFTING_TABLE,
        Blocks.CRAFTER,
        Blocks.JUKEBOX,
        Blocks.DECORATED_POT,
        Blocks.ANVIL,
        Blocks.REPEATER,
        Blocks.COMPARATOR,
        Blocks.CHIPPED_ANVIL,
        Blocks.DAMAGED_ANVIL,
        Blocks.BREWING_STAND,
        Blocks.HOPPER,
        Blocks.DROPPER,
        Blocks.DISPENSER,
        Blocks.ENCHANTING_TABLE,
        Blocks.SCAFFOLDING,
        Blocks.LECTERN,
        Blocks.NOTE_BLOCK,
        Blocks.SMITHING_TABLE,
        Blocks.CARTOGRAPHY_TABLE,
        Blocks.BARREL,
        Blocks.BELL,
        Blocks.SWEET_BERRY_BUSH,
        Blocks.POWDER_SNOW_CAULDRON,
        Blocks.CAULDRON,
        Blocks.FURNACE,
        Blocks.BLAST_FURNACE,
        Blocks.SMOKER,
        Blocks.LEVER,
        Blocks.LOOM,
        Blocks.STONECUTTER,
        Blocks.BEACON,
        Blocks.REDSTONE_WIRE,
        Blocks.GRINDSTONE
    );


    /**
     * 需要潜行才能交互的方块类列表
     */
    public static final List<Class> SNEAK_BLOCK_CLASSES = Arrays.asList(
        DoorBlock.class,
        ButtonBlock.class,
        TrapdoorBlock.class,
        HangingSignBlock.class,
        ShulkerBoxBlock.class,
        SignBlock.class,
        WallSignBlock.class);


    // ==================== 基础检测 ====================

    public static Block getBlock(BlockPos pos) {
        return mc.world.getBlockState(pos).getBlock();
    }

    public static boolean canReplace(BlockPos pos) {
        return mc.world.getBlockState(pos).isReplaceable();
    }

    /**
     * 获取玩家眼部位置的坐标
     *
     * @return 玩家眼部位置的 Vec3d 坐标
     */
    public static Vec3d getEyesPos() {
        return mc.player.getEyePos();
    }

    /**
     * 检查指定方块是否属于需要潜行才能交互的方块类型
     *
     * @param block 要检查的方块
     * @return 如果是需要潜行的方块类型则返回 true，否则返回 false
     */
    public static boolean isSneakBlockClass(Block block) {
        if (block == null) {
            return false;
        } else {
            for (Class clazz : SNEAK_BLOCK_CLASSES) {
                if (clazz.isInstance(block)) {
                    return true;
                }
            }

            return false;
        }
    }

    // ==================== 实体扫描 ====================

    public static List<Entity> getEntities(Box box) {
        List<Entity> list = new ArrayList<>();

        for (Entity entity : mc.world.getEntities()) {
            if (entity != null && entity.getBoundingBox().intersects(box)) {
                list.add(entity);
            }
        }

        return list;
    }

    public static boolean hasEntityHere(BlockPos pos, boolean ignoreCrystal) {
        for (Entity entity : getEntities(new Box(pos))) {
            if (entity.isAlive()
                && !(entity instanceof ItemEntity)
                && !(entity instanceof ExperienceOrbEntity)
                && !(entity instanceof ExperienceBottleEntity)
                && !(entity instanceof ArrowEntity)
                && (!ignoreCrystal || !(entity instanceof EndCrystalEntity))) {
                if (entity instanceof ArmorStandEntity) {
                }

                return true;
            }
        }

        return false;
    }

    // ==================== 射线 / 距离检测 ====================

    /**
     * 检查是否能看到方块的指定面（射线检测）
     *
     * @param pos  方块位置
     * @param side 要检查的方块面方向
     * @return 如果能看到指定面则返回 true，否则返回 false
     */
    public static boolean canSeeBlockFace(BlockPos pos, Direction side) {
        if (side == null) {
            return false;
        } else {
            Vec3d testVec = pos.toCenterPos()
                .add(
                    side.getVector().getX() * 0.5,
                    side.getVector().getY() * 0.5,
                    side.getVector().getZ() * 0.5
                );
            HitResult result = mc
                .world
                .raycast(new RaycastContext(getEyesPos(), testVec,
                    RaycastContext.ShapeType.COLLIDER, RaycastContext.FluidHandling.NONE, mc.player));
            return result == null || result.getType() == HitResult.Type.MISS;
        }
    }

    public static Direction getPlaceSide(BlockPos pos, double distance) {
        double bestSquaredDist = Integer.MAX_VALUE;
        Direction side = null;

        for (Direction i : Direction.values()) {
            if (canClick(pos.offset(i)) && !canReplace(pos.offset(i)) && canSeeBlockFace(pos.offset(i), i.getOpposite())) {
                double squaredDist = mc
                    .player
                    .getEyePos()
                    .squaredDistanceTo(
                        pos.toCenterPos()
                            .add(
                                i.getVector().getX() * 0.5,
                                i.getVector().getY() * 0.5,
                                i.getVector().getZ() * 0.5
                            )
                    );
                if (!(MathHelper.sqrt((float) squaredDist) > distance) && (side == null || squaredDist < bestSquaredDist)) {
                    side = i;
                    bestSquaredDist = squaredDist;
                }
            }
        }

        return side;
    }

    public static boolean canPlaceWithDis(BlockPos pos, double dis, boolean ignoreCrystal) {
        if (getPlaceSide(pos, dis) == null) {
            return false;
        }
        return canReplace(pos) && !hasEntityHere(pos, ignoreCrystal);
    }

    // ==================== 方向计算 ====================

    /**
     * 获取可以交互的方向
     *
     * @param blockPos        方块位置
     * @param strictDirection 是否启用严格方向检查
     * @return 可以交互的方向，如果没有则返回 null
     */
    public static Direction getInteractDirection(BlockPos blockPos, boolean strictDirection) {
        Set<Direction> ncpDirections = getPlaceDirectionsNCP(mc.player.getEyePos(), blockPos.toCenterPos());
        Direction interactDirection = null;

        for (Direction direction : Direction.values()) {
            BlockState state = mc.world.getBlockState(blockPos.offset(direction));
            if (!state.isAir()
                && !(state.getBlock() instanceof FluidBlock)
                && (!strictDirection || ncpDirections.contains(direction.getOpposite()))) {
                interactDirection = direction;
                break;
            }
        }

        return interactDirection == null ? null : interactDirection.getOpposite();
    }

    /**
     * 获取 NCP（NoCheatPlus）兼容的放置方向集合
     *
     * @param eyePos   眼部位置
     * @param blockPos 方块位置
     * @return 可用的放置方向集合
     */
    public static Set<Direction> getPlaceDirectionsNCP(Vec3d eyePos, Vec3d blockPos) {
        return getPlaceDirectionsNCP(eyePos.x, eyePos.y, eyePos.z, blockPos.x, blockPos.y, blockPos.z);
    }

    /**
     * 根据坐标差计算 NCP 兼容的放置方向集合
     *
     * @param eyeX    眼部 X 坐标
     * @param eyeY    眼部 Y 坐标
     * @param eyeZ    眼部 Z 坐标
     * @param targetX 目标 X 坐标
     * @param targetY 目标 Y 坐标
     * @param targetZ 目标 Z 坐标
     * @return 可用的放置方向集合
     */
    public static Set<Direction> getPlaceDirectionsNCP(double eyeX, double eyeY, double eyeZ, double targetX, double targetY, double targetZ) {
        double xdiff = eyeX - targetX;
        double ydiff = eyeY - targetY;
        double zdiff = eyeZ - targetZ;
        Set<Direction> dirs = new HashSet<>(6);
        if (ydiff > 0.5) {
            dirs.add(Direction.UP);
        } else if (ydiff < -0.5) {
            dirs.add(Direction.DOWN);
        } else {
            dirs.add(Direction.UP);
            dirs.add(Direction.DOWN);
        }

        if (xdiff > 0.5) {
            dirs.add(Direction.EAST);
        } else if (xdiff < -0.5) {
            dirs.add(Direction.WEST);
        } else {
            dirs.add(Direction.EAST);
            dirs.add(Direction.WEST);
        }

        if (zdiff > 0.5) {
            dirs.add(Direction.SOUTH);
        } else if (zdiff < -0.5) {
            dirs.add(Direction.NORTH);
        } else {
            dirs.add(Direction.SOUTH);
            dirs.add(Direction.NORTH);
        }

        return dirs;
    }

    // ==================== 交互动作 ====================

    public static boolean canClick(BlockPos pos) {
        return mc.world.getBlockState(pos).isSolid()
            && (!SNEAK_BLOCKS.contains(getBlock(pos)) && !(getBlock(pos) instanceof BedBlock) || mc.player.isSneaking());
    }

    /**
     * 检查指定位置是否可以放置方块
     *
     * @param pos 要检查的方块位置
     * @return 如果可以放置方块则返回 true，否则返回 false
     */
    public static boolean canPlace(BlockPos pos) {
        return getInteractDirection(pos, true) != null;
    }

    /**
     * 检查指定位置是否可以放置方块，支持严格方向检查
     *
     * @param pos             要检查的方块位置
     * @param strictDirection 是否启用严格方向检查
     * @return 如果可以放置方块则返回 true，否则返回 false
     */
    public static boolean canPlace(BlockPos pos, boolean strictDirection) {
        return getInteractDirection(pos, strictDirection) != null;
    }

    /**
     * 在指定位置放置方块（使用默认参数）
     *
     * @param pos 要放置方块的位置
     * @return 如果成功放置方块则返回 true，否则返回 false
     */
    public static boolean placeBlock(BlockPos pos) {
        return placeBlock(pos, true, true);
    }


    /**
     * 在指定位置放置方块（使用默认参数）
     *
     * @param pos 要放置方块的位置
     * @return 如果成功放置方块则返回 true，否则返回 false
     */
    public static boolean placeBlock(BlockPos pos, Item item) {

        int slot = BagUtil.findItemInventorySlot(item);
        if (slot == -1) {
            return false;
        }
        if (mc.player.squaredDistanceTo(pos.getX(), pos.getY(), pos.getZ()) > 36) {
            return false;
        }

        BagUtil.doSwap(slot);

        boolean placed = placeBlock(pos, true, true);

        BagUtil.doSwap(slot);
        return placed;
    }

    /**
     * 在指定位置放置方块，支持自定义参数
     *
     * @param pos             要放置方块的位置
     * @param strictDirection 是否启用严格方向检查
     * @param rotate          是否自动旋转视角
     * @return 如果成功放置方块则返回 true，否则返回 false
     */
    public static boolean placeBlock(BlockPos pos, boolean strictDirection, boolean rotate) {
        Direction direction = getInteractDirection(pos, strictDirection);
        if (direction == null) {
            return false;
        } else {
            BlockPos neighbor = pos.offset(direction.getOpposite());
            return placeBlock(neighbor, direction, rotate);
        }
    }

    /**
     * 在指定位置和方向放置方块
     *
     * @param pos       方块位置
     * @param direction 放置方向
     * @param rotate    是否自动旋转视角
     * @return 如果成功放置方块则返回 true，否则返回 false
     */
    public static boolean placeBlock(BlockPos pos, Direction direction, boolean rotate) {

        Vec3d hitVec = pos.toCenterPos().add(new Vec3d(direction.getUnitVector()).multiply(0.5));
        if (rotate) {
            boolean rot = RotationManager.getInstance().register(new Rotation(hitVec).setPriority(10));
            if (!rot) {
                return false;
            }
        }

        boolean placed = placeBlockImmediately(new BlockHitResult(hitVec, direction, pos, false));
        RotationManager.getInstance().sync();
        return placed;
    }

    /**
     * 使用方块命中结果 立即放置方块，处理潜行和挥手逻辑
     *
     * @param result 方块命中结果
     * @return 如果成功放置方块则返回 true，否则返回 false
     */
    public static boolean placeBlockImmediately(BlockHitResult result) {
        BlockState state = mc.world.getBlockState(result.getBlockPos());
        boolean shouldSneak = (SNEAK_BLOCKS.contains(state.getBlock())
            || isSneakBlockClass(mc.world.getBlockState(result.getBlockPos()).getBlock()))
            && !mc.player.isSneaking();
        if (shouldSneak) {
            Via.sendPressShift();
            mc.player.setSneaking(true);
        }

        ActionResult actionResult = placeBlockInternally(result);

        if (shouldSneak) {
            Via.sendReleaseShift();
            mc.player.setSneaking(false);
        }

        return actionResult.isAccepted();
    }

    /**
     * 内部方块放置方法
     *
     * @param hitResult 方块命中结果
     * @return 交互结果
     */
    private static ActionResult placeBlockInternally(BlockHitResult hitResult) {
        return mc.interactionManager.interactBlock(mc.player, Hand.MAIN_HAND, hitResult);
    }

    /**
     * 目的是在指定方向点击一个方块，可选是否旋转视角，支持设置挥手方向。
     * pos	BlockPos	要点击的方块位置（block 坐标）
     * side	WalkDirection	点击方块的哪一侧（如 WalkDirection.UP）
     * rotate	boolean	是否旋转视角对准点击位置
     * hand	Hand	使用哪只手点击（MAIN_HAND 或 OFF_HAND）
     * swingSide	SwingSide	玩家动画挥手方向（仅客户端视觉）
     * <p>
     *
     * @param pos
     * @param side
     * @param rotate
     * @param hand
     */
    public static void clickBlock(BlockPos pos, Direction side, boolean rotate, Hand hand) {
        Vec3d directionVec = new Vec3d(
            pos.getX()
                + 0.5
                + side.getVector().getX() * 0.5,
            pos.getY()
                + 0.5
                + side.getVector().getY() * 0.5,
            pos.getZ()
                + 0.5
                + side.getVector().getZ() * 0.5
        );
        BlockHitResult result = new BlockHitResult(directionVec, side, pos, false);
        if (rotate) {
            boolean rot = RotationManager.getInstance().register(new Rotation(directionVec).setPriority(10));
            if (!rot) {
                return;
            }
        }

        BaseModule.sendSequencedPacket(id -> new PlayerInteractBlockC2SPacket(hand, result, id));
        RotationManager.getInstance().sync();
    }


}
