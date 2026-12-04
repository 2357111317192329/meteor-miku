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
import meteordevelopment.orbit.EventHandler;
import net.minecraft.block.Block;
import net.minecraft.block.Blocks;
import net.minecraft.block.SlabBlock;
import net.minecraft.block.enums.SlabType;
import net.minecraft.item.Items;
import net.minecraft.state.property.Properties;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.MathHelper;
import net.minecraft.util.math.Vec3d;

import java.util.ArrayList;
import java.util.List;

public class RoadBuilder extends BaseModule {
    SettingGroup sgGeneral = settings.getDefaultGroup();
    SettingGroup renderGeneral = settings.createGroup("渲染");

    Setting<Double> range = sgGeneral.add(new DoubleSetting.Builder()
        .name("建造范围")
        .description("自动建造的最大范围")
        .defaultValue(4)
        .range(0, 6)
        .build()
    );
    Setting<Block> blockType = sgGeneral.add(new BlockSetting.Builder()
        .name("方块")
        .description("选择用于建造的方块")
        .defaultValue(Blocks.COBBLESTONE)
        .build()
    );

    Setting<SlapType> slapType = sgGeneral.add(new EnumSetting.Builder<SlapType>()
        .name("半砖方向(如果有)")
        .description("半砖方向")
        .defaultValue(SlapType.UP)
        .visible(() -> blockType.get() instanceof SlabBlock)
        .build()
    );

    Setting<Integer> blocksPer = sgGeneral.add(new IntSetting.Builder()
        .name("每次放置数量")
        .description("每tick最多尝试放置的方块数量。单个发送窗口(默认300ms)内最多9个有效配额,设更高不会更快。")
        .defaultValue(2)
        .sliderRange(1, 6)
        .build()
    );

    /**
     * 发送窗口(ms) - 服务端 spam-limiter.incoming-packet-threshold
     */
    Setting<Integer> sendWindowMs = sgGeneral.add(new IntSetting.Builder()
        .name("配额窗口时长")
        .description("服务端的配额窗口(ms)。每个窗口内前9个放置包有效,之后会被服务端静默丢弃。\n"
            + "300 = 默认服务端配置(Folia/Paper)。\n"
            + "若服务端改过此值需同步调整;设为0则关闭节流,会大量丢包。")
        .defaultValue(300)
        .sliderRange(0, 500)
        .build()
    );

    Setting<Integer> delay = sgGeneral.add(new IntSetting.Builder()
        .name("放置延迟")
        .description("放置方块之间的延迟时间（单位：tick）")
        .defaultValue(0)
        .sliderRange(0, 20)
        .build()
    );
    Setting<Boolean> render = renderGeneral.add(new BoolSetting.Builder()
        .name("显示渲染")
        .description("是否显示待放置方块的渲染预览")
        .defaultValue(true)
        .build()
    );
    Setting<ShapeMode> shapeMode = renderGeneral.add(new EnumSetting.Builder<ShapeMode>()
        .name("渲染模式")
        .description("选择渲染的显示模式")
        .defaultValue(ShapeMode.Both)
        .build()
    );
    Setting<SettingColor> readySideColor = renderGeneral.add(new ColorSetting.Builder()
        .name("侧面颜色")
        .description("待放置方块渲染的侧面填充颜色")
        .defaultValue(new SettingColor(135, 206, 235, 30))//天空蓝色
        .build()
    );
    Setting<SettingColor> readyLineColor = renderGeneral.add(new ColorSetting.Builder()
        .name("线条颜色")
        .description("待放置方块渲染的边框线条颜色")
        .defaultValue(new SettingColor(100, 149, 237, 80)) //矢车菊蓝色
        .build()
    );

    List<BlockPos> placeList = new ArrayList<>();
    int tickCounter = 0;
    int tickBlockCount = 0;

    // ==================== 发送配额调度器 ====================

    /**
     * 单个窗口内有效的放置包配额(镜像服务端 limitedPackets >= 8 的判定)
     */
    private static final int WINDOW_QUOTA = 9;

    /**
     * 窗口起点(客户端 System.currentTimeMillis 毫秒)
     */
    private long windowStartMs = -1;

    /**
     * 当前窗口内已发送的放置包数
     */
    private int windowUsed = 0;

    /**
     * 本 tick 允许的放置包数量(已综合每tick数量与窗口剩余配额)
     */
    private int tickQuotaLimit = 0;

    /**
     * 位置缓存管理器，防止短时间重复放置
     */
    private final PositionCache positionCache = new PositionCache(500L); // 1秒过期

    public RoadBuilder() {
        super(CATEGORY_MIKU_BUILD,
            "脚下快速搭平台",
            "自动建造平台或脚下搭路，需要手动放第一块"
        );
    }

    @Override
    public void onActivate() {
        super.onActivate();
        resetQuota();
        positionCache.startCleanupThread();
    }

    @Override
    public void onDeactivate() {
        tickBlockCount = 0;
        resetQuota();
        positionCache.shutdown(); // 关闭缓存管理器
    }

    /**
     * 重置配额调度器状态
     */
    private void resetQuota() {
        windowStartMs = -1;
        windowUsed = 0;
        tickQuotaLimit = 0;
    }

    /**
     * 推进发送配额调度器,返回本 tick 可消耗的放置包数量
     *
     * <p>镜像服务端 checkLimit 的窗口语义:每 300ms 一个窗口,窗口内前 9 个
     * 放置包有效,之后被静默丢弃。服务端窗口以「首个到达的包」为锚点并在
     * 收到下一个包时才判断是否刷新,因此这里采用「突发 + 空闲补满」而非
     * 均匀降速,使每个包都落在有效配额内。
     *
     * @return 本 tick 可用的配额数,0 表示需等待
     */
    private int tickQuota() {
        int window = sendWindowMs.get();

        // 关闭节流:完全按用户设置发送(会大量丢包,但保留兼容性)
        if (window <= 0) {
            return blocksPer.get();
        }

        long now = System.currentTimeMillis();

        // 窗口未建立或已过期 -> 开新窗口,配额回满
        if (windowStartMs == -1 || now - windowStartMs >= window) {
            windowStartMs = now;
            windowUsed = 0;
        }

        int remain = WINDOW_QUOTA - windowUsed;
        if (remain <= 0) {
            return 0; // 配额耗尽,等下一个窗口
        }

        return Math.min(remain, blocksPer.get());
    }

    /**
     * 消耗一次配额
     */
    private void consumeQuota() {
        windowUsed++;
    }

    @EventHandler
    public void onTick(TickEvent.Pre event) {
        // 玩家正在使用物品（吃东西/使用弓等）时，完全跳过本刻，避免打断
        if (mc.player.isUsingItem()) return;

        placeList.clear();
        tickBlockCount = 0;

        // 使用 tick 计时
        if (tickCounter < delay.get()) {
            tickCounter++;
            return;
        }
        tickCounter = 0;

        // 推进配额调度器,得出本 tick 可用的放置包配额
        tickQuotaLimit = tickQuota();
        if (tickQuotaLimit <= 0) {
            return; // 本窗口配额已耗尽,等待下一个窗口
        }

        Vec3d eyePos = mc.player.getEyePos();
        BlockPos centerPos = new BlockPos((int) Math.round(eyePos.x), (int) Math.round(eyePos.y), (int) Math.round(eyePos.z));

        List<BlockPos> spheres = WorldUtils.getSphere(range.get());

        for (BlockPos pos : spheres) {

            if ((blockType.get() instanceof SlabBlock && slapType.get() == SlapType.DOWN)) {
                Direction direction = BaritoneUtil.getInteractDirection(pos, true);
                if (BaritoneUtil.canSeeBlockFace(pos, direction)
                    && mc.world.getBlockState(pos).getBlock().asItem() == Items.AIR
                    && isAdjacent(pos)
                    && pos.getY() == mc.player.getBlockPos().getY()) {
                    tryPlace(pos);
                }
            } else if (BaritoneUtil.canPlace(pos, true)
                && isAdjacent(pos)
                && pos.getY() == mc.player.getBlockPos().down().getY()
                && mc.world.getBlockState(pos).getBlock().asItem() == Items.AIR) {
                tryPlace(pos);
            }
        }
    }

    @EventHandler
    private void onRender(Render3DEvent event) {
        if (render.get()
            && placeList.size() > 0
            && (BagUtil.find(blockType.get().asItem()).found())) {
            for (int i = 0; i < placeList.size(); i++) {
                double x1 = placeList.get(i).getX();
                double y1 = placeList.get(i).getY();
                double z1 = placeList.get(i).getZ();
                double x2 = placeList.get(i).getX() + 1;
                double y2 = placeList.get(i).getY() + 1;
                double z2 = placeList.get(i).getZ() + 1;
                event.renderer.box(x1, y1, z1, x2, y2, z2, readySideColor.get(), readyLineColor.get(), shapeMode.get(), 0);
            }
        }
    }

    private void tryPlace(BlockPos pos) {
        if (pos == null) {
            return;
        }
        if (placeList.contains(pos)) {
            return;
        }
        if (tickBlockCount >= tickQuotaLimit) {
            return;
        }

        // 检查位置是否在缓存中（防止短时间重复放置）
        if (positionCache.isInCache(pos)) {
            return;
        }

        double distance = BaritoneUtil.getEyesPos().squaredDistanceTo(pos.toCenterPos());

        if (MathHelper.sqrt((float) distance) > range.get()) {
            return;
        }

        int slotResult = BagUtil.findItemInventorySlotGrim(blockType.get().asItem());

        if (slotResult == -1) {
            return;
        }

        placeList.add(pos);
        BagUtil.doSwap(slotResult);

        // 根据方块类型和 slapType 设置选择放置方式
        boolean placed = false;
        if (blockType.get() instanceof SlabBlock) {
            if (slapType.get() == SlapType.UP) {
                placed = BaritoneUtil.placeUpBlock(pos, true, true, true);
            } else {
                placed = BaritoneUtil.placeDownBlock(pos, true, true, true);
            }
        } else {
            placed = BaritoneUtil.placeBlock(pos);
        }

        BagUtil.doSwap(slotResult);
        BagUtil.sync();
        tickBlockCount++;
        consumeQuota();

        // 将位置添加到缓存，记录放置尝试（无论成功或失败）
        positionCache.addToCache(pos);
    }

    private boolean isAdjacent(BlockPos pos) {
        Block selectedBlock = blockType.get();
        SlapType slabTypeSetting = slapType.get();
        boolean isSlabBlock = selectedBlock instanceof SlabBlock;

        for (Direction direction : Direction.values()) {
            if (direction == Direction.DOWN || direction == Direction.UP) {
                continue;
            }

            BlockPos neighborPos = pos.offset(direction);
            Block neighborBlock = mc.world.getBlockState(neighborPos).getBlock();

            if (isSlabBlock) {
                if (neighborBlock instanceof SlabBlock) {
                    SlabType neighborSlabType = mc.world.getBlockState(neighborPos).get(Properties.SLAB_TYPE);

                    if (slabTypeSetting == SlapType.UP && neighborSlabType == SlabType.TOP) {
                        return true;
                    } else if (slabTypeSetting == SlapType.DOWN &&
                        (neighborSlabType == SlabType.BOTTOM || neighborSlabType == SlabType.DOUBLE)) {
                        return true;
                    }
                }
            } else {
                if (neighborBlock == selectedBlock) {
                    return true;
                }
            }
        }

        return false;
    }


    enum SlapType {
        UP,
        DOWN;
    }

}
