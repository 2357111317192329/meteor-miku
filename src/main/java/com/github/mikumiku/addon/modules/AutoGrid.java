package com.github.mikumiku.addon.modules;

import com.github.mikumiku.addon.BaseModule;
import com.github.mikumiku.addon.util.BagUtil;
import com.github.mikumiku.addon.util.BaritoneUtil;
import com.github.mikumiku.addon.util.PositionCache;
import com.github.mikumiku.addon.util.WorldUtils;
import meteordevelopment.meteorclient.events.render.Render3DEvent;
import meteordevelopment.meteorclient.events.world.TickEvent;
import meteordevelopment.meteorclient.renderer.ShapeMode;
import meteordevelopment.meteorclient.settings.*;
import meteordevelopment.meteorclient.utils.render.color.SettingColor;
import meteordevelopment.meteorclient.utils.world.BlockUtils;
import meteordevelopment.orbit.EventHandler;
import net.minecraft.block.Block;
import net.minecraft.block.BlockState;
import net.minecraft.block.Blocks;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * 按固定间隔在脚下铺设一层方块，形成网状结构。
 *
 * <p>网格以世界坐标为基准对齐（x % 间隔 == 0 且 z % 间隔 == 0），
 * 因此间隔内不会重复铺设，且只会在同一个 Y 层上铺一层。</p>
 */
public class AutoGrid extends BaseModule {
    // ========== 设置组 ==========
    private final SettingGroup sgGeneral = settings.getDefaultGroup();
    private final SettingGroup sgRender = settings.createGroup("渲染");

    // ========== 基础设置 ==========
    private final Setting<Block> targetBlock = sgGeneral.add(
        new BlockSetting.Builder()
            .name("方块")
            .description("要铺设的方块, 默认火把")
            .defaultValue(Blocks.TORCH)
            .build()
    );

    private final Setting<Integer> spacing = sgGeneral.add(
        new IntSetting.Builder()
            .name("间隔")
            .description("网格间隔(格). 间隔内不再铺设, 1 表示铺满整层")
            .defaultValue(4)
            .sliderRange(1, 16)
            .build()
    );

    private final Setting<Boolean> singleLayer = sgGeneral.add(
        new BoolSetting.Builder()
            .name("只铺一层")
            .description("不在自己刚放过的方块上继续叠放, 保证同一列只铺一块")
            .defaultValue(true)
            .build()
    );

    private final Setting<Integer> placementDelay = sgGeneral.add(
        new IntSetting.Builder()
            .name("延迟")
            .description("放置之间的延迟(刻)")
            .defaultValue(1)
            .build()
    );

    private final Setting<Integer> blockPerTick = sgGeneral.add(
        new IntSetting.Builder()
            .name("每刻放置数量")
            .description("每刻放置多少方块")
            .defaultValue(2)
            .sliderRange(1, 10)
            .build()
    );

    private final Setting<Double> detectionRange = sgGeneral.add(
        new DoubleSetting.Builder()
            .name("范围")
            .description("方块放置范围")
            .defaultValue(4.5)
            .range(1.0, 6.0)
            .build()
    );

    // ========== 渲染设置 ==========
    private final Setting<Boolean> renderEnabled = sgRender.add(
        new BoolSetting.Builder()
            .name("渲染")
            .description("渲染方块位置")
            .defaultValue(true)
            .build()
    );

    private final Setting<ShapeMode> renderMode = sgRender.add(
        new EnumSetting.Builder<ShapeMode>()
            .name("形状模式")
            .description("如何渲染方块")
            .defaultValue(ShapeMode.Both)
            .build()
    );

    private final Setting<SettingColor> sideColor = sgRender.add(
        new ColorSetting.Builder()
            .name("侧面颜色")
            .description("渲染方块侧面的颜色")
            .defaultValue(new SettingColor(255, 180, 90, 45))
            .build()
    );

    private final Setting<SettingColor> lineColor = sgRender.add(
        new ColorSetting.Builder()
            .name("线条颜色")
            .description("渲染方块线条的颜色")
            .defaultValue(new SettingColor(255, 200, 120, 180))
            .build()
    );

    // ========== 运行时状态 ==========
    private final List<BlockPos> placePositions = new ArrayList<>();

    /**
     * 本次开启后已经铺过的列(x,z)，用于保证同一列只铺一层
     */
    private final Set<BlockPos> placedColumns = new HashSet<>();

    private int currentDelay;

    /**
     * 位置缓存管理器，防止短时间重复放置
     */
    private final PositionCache positionCache = new PositionCache(500L);

    public AutoGrid() {
        super(CATEGORY_MIKU_BUILD, "网格铺放", "按设定间隔在脚下铺一层方块(默认火把), 形成网状, 间隔内不会重复铺设");
    }

    @Override
    public void onActivate() {
        super.onActivate();
        placePositions.clear();
        placedColumns.clear();
        currentDelay = 0;
        positionCache.startCleanupThread();
    }

    @Override
    public void onDeactivate() {
        placePositions.clear();
        placedColumns.clear();
        currentDelay = 0;
        positionCache.shutdown();
    }

    /**
     * 主刻事件：扫描落在网格点上的可放置位置并执行放置
     */
    @EventHandler
    private void onTick(TickEvent.Pre event) {
        if (mc.player == null || mc.world == null) {
            return;
        }

        // 检查延迟计时器
        if (currentDelay < placementDelay.get()) {
            currentDelay++;
            return;
        }

        currentDelay = 0;
        scanPlacementPositions();

        if (placePositions.isEmpty()) {
            return;
        }

        // 获取物品栏中的方块
        int slot = getBlockSlot();
        if (slot == -1) {
            return;
        }

        // 计算本刻应放置的方块数量
        int placementCount = Math.min(blockPerTick.get(), placePositions.size());

        for (int i = 0; i < placementCount; i++) {
            BlockPos pos = placePositions.get(i);

            // 检查位置是否在缓存中（防止短时间重复放置）
            if (positionCache.isInCache(pos)) {
                continue;
            }

            // 交换到目标物品并尝试放置
            BagUtil.doSwap(slot);
            boolean placed = BaritoneUtil.placeBlock(pos, true, true, true);
            BagUtil.doSwap(slot);
            BagUtil.sync();

            if (placed) {
                placedColumns.add(columnOf(pos));
            }

            // 成功或失败都短暂冷却，避免对同一位置疯狂发包
            positionCache.addToCache(pos);
        }
    }

    /**
     * 扫描周围落在网格点上的可放置位置
     */
    private void scanPlacementPositions() {
        placePositions.clear();
        float range = detectionRange.get().floatValue();

        for (BlockPos pos : WorldUtils.getSphere(range)) {
            if (!isGridAligned(pos)) {
                continue;
            }

            if (positionCache.isInCache(pos)) {
                continue;
            }

            if (singleLayer.get() && placedColumns.contains(columnOf(pos))) {
                continue;
            }

            if (canPlaceAt(pos)) {
                placePositions.add(pos);
            }
        }
    }

    /**
     * 判断位置是否落在网格点上（以世界坐标为基准）
     */
    private boolean isGridAligned(BlockPos pos) {
        int step = Math.max(1, spacing.get());
        return Math.floorMod(pos.getX(), step) == 0 && Math.floorMod(pos.getZ(), step) == 0;
    }

    /**
     * 判断指定位置是否可以放置方块
     */
    private boolean canPlaceAt(BlockPos pos) {
        // 不往自己脚下放
        if (pos.equals(mc.player.getBlockPos())) {
            return false;
        }

        BlockState currentState = mc.world.getBlockState(pos);
        BlockState downState = mc.world.getBlockState(pos.down());

        // 条件1：目标格是空气或可替换方块，且没有液体
        boolean isReplaceable = (currentState.isAir() || currentState.isReplaceable())
            && currentState.getFluidState().isEmpty();
        if (!isReplaceable) {
            return false;
        }

        // 条件2：下方必须有完整的顶面支撑(整块/上半砖等)，保证只铺地面这一层
        if (!downState.isSideSolidFullSquare(mc.world, pos.down(), Direction.UP)
            || BaritoneUtil.SNEAK_BLOCKS.contains(downState.getBlock())) {
            return false;
        }

        // 条件3：上方有空间（火把、灯笼这类需要净空）
        if (!mc.world.getBlockState(pos.up()).isAir()) {
            return false;
        }

        return BaritoneUtil.canPlace(pos, true) && BlockUtils.canPlace(pos);
    }

    /**
     * 获取物品栏中目标方块的槽位
     */
    private int getBlockSlot() {
        return BagUtil.findBlockInventorySlotGrim(targetBlock.get());
    }

    /**
     * 取位置所在的列(忽略 Y 轴)，用于单层去重
     */
    private BlockPos columnOf(BlockPos pos) {
        return new BlockPos(pos.getX(), 0, pos.getZ());
    }

    /**
     * 渲染可放置的方块位置
     */
    @EventHandler
    private void onRender(Render3DEvent event) {
        if (!renderEnabled.get() || placePositions.isEmpty() || getBlockSlot() == -1) {
            return;
        }

        for (BlockPos pos : placePositions) {
            double x1 = pos.getX();
            double y1 = pos.getY();
            double z1 = pos.getZ();
            double x2 = x1 + 1;
            double y2 = y1 + 1;
            double z2 = z1 + 1;

            event.renderer.box(x1, y1, z1, x2, y2, z2, sideColor.get(), lineColor.get(), renderMode.get(), 0);
        }
    }
}
