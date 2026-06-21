package com.github.mikumiku.addon.modules;

import com.github.mikumiku.addon.BaseModule;
import com.github.mikumiku.addon.util.Via;
import com.seedfinding.mccore.version.MCVersion;
import meteordevelopment.meteorclient.events.world.TickEvent;
import meteordevelopment.meteorclient.settings.*;
import meteordevelopment.meteorclient.systems.modules.Modules;
import meteordevelopment.meteorclient.systems.modules.movement.elytrafly.ElytraFlightModes;
import meteordevelopment.meteorclient.systems.modules.movement.elytrafly.ElytraFly;
import meteordevelopment.meteorclient.utils.player.ChatUtils;
import meteordevelopment.meteorclient.utils.player.FindItemResult;
import meteordevelopment.meteorclient.utils.player.InvUtils;
import meteordevelopment.meteorclient.utils.world.BlockUtils;
import meteordevelopment.orbit.EventHandler;
import net.minecraft.block.Blocks;
import net.minecraft.entity.Entity;
import net.minecraft.entity.decoration.ItemFrameEntity;
import net.minecraft.item.Items;
import net.minecraft.screen.GenericContainerScreenHandler;
import net.minecraft.screen.ShulkerBoxScreenHandler;
import net.minecraft.text.Text;
import net.minecraft.util.Hand;
import net.minecraft.util.hit.BlockHitResult;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.Vec3d;

public class AutoElytraHarvester extends BaseModule {
    // --- 设置分组 ---
    private final SettingGroup sgGeneral = settings.getDefaultGroup();


    // 种子设置
    private final Setting<String> seedInput = sgGeneral.add(new StringSetting.Builder()
        .name("种子")
        .description("输入服务器种子(默认3C3U种子)")
        .defaultValue("-7346913998703726680")
        .build()
    );

    private final Setting<MCVersion> mcVersion = sgGeneral.add(new EnumSetting.Builder<MCVersion>()
        .name("MC版本")
        .description("选择Minecraft版本")
        .defaultValue(MCVersion.latest())
        .build()
    );

    private final Setting<Integer> lowY = sgGeneral.add(new IntSetting.Builder()
        .name("低Y下线")
        .description("当Y坐标低于此值时自动下线保护")
        .defaultValue(10)
        .min(0)
        .max(255)
        .build()
    );

    private final Setting<Integer> cruiseY = sgGeneral.add(new IntSetting.Builder()
        .name("巡航Y高度")
        .description("当Y坐标低于此值时自动下线保护")
        .defaultValue(320)
        .sliderRange(160, 1000)
        .build()
    );

    private final Setting<Boolean> logoutOnFull = sgGeneral.add(new BoolSetting.Builder()
        .name("背包满下线")
        .description("当背包彻底装满时自动下线")
        .defaultValue(true)
        .build()
    );
    private final Setting<Boolean> autoFirework = sgGeneral.add(new BoolSetting.Builder()
        .name("自动补充烟花")
        .description("自动从背包潜影盒补充烟花")
        .defaultValue(true)
        .build()
    );

    private final Setting<Boolean> autokill = sgGeneral.add(new BoolSetting.Builder()
        .name("配置Miku杀戮")
        .description("配置Miku杀戮")
        .defaultValue(true)
        .build()
    );

    private final Setting<Boolean> autodrop = sgGeneral.add(new BoolSetting.Builder()
        .name("配置自动丢垃圾")
        .description("设置自动丢潜影壳、紫伯块 等")
        .defaultValue(true)
        .build()
    );
    private final Setting<Boolean> autoxp = sgGeneral.add(new BoolSetting.Builder()
        .name("配置自动丢XP")
        .description("稿子耐久低于50自动丢XP")
        .defaultValue(true)
        .build()
    );

    private final Setting<Boolean> autoElytraUnbreak = sgGeneral.add(new BoolSetting.Builder()
        .name("配置无消耗鞘翅耐久")
        .description("设置")
        .defaultValue(true)
        .build()
    );

    private final Setting<Boolean> grabDiamond = sgGeneral.add(new BoolSetting.Builder()
        .name("顺手拿点钻石")
        .description("设置")
        .defaultValue(false)
        .build()
    );

    // --- 状态机定义 ---
    private enum State {
        GET_TARGET, TAKE_OFF, FLYING, DIG_DOWN, CHECK_FRAME, LOOT,
        PLACE_SHULKER, OPEN_SHULKER, FILL_SHULKER, BREAK_SHULKER,
        PLACE_ECHEST, OPEN_ECHEST, FILL_ECHEST, BREAK_ECHEST, ESCAPE
    }

    private State currentState = State.GET_TARGET;
    private BlockPos targetShipPos = null;
    private BlockPos targetInteractPos = null;
    private int tickDelay = 0;

    public AutoElytraHarvester() {
        super("鞘翅进货", "自动搜刮末地船鞘翅并收纳至潜影盒、末影箱。无需烟花，使用无烟飞行。");
    }

    @Override
    public void onActivate() {
        currentState = State.GET_TARGET;
        targetShipPos = null;
        targetInteractPos = null;
        tickDelay = 0;
        ChatUtils.info("鞘翅自动进货 已启动！");
    }

    @EventHandler
    private void onTick(TickEvent.Pre event) {
        if (mc.player == null || mc.world == null) return;

        // 1. 全局安全退出拦截
        if (mc.player.getY() < lowY.get()) {
            disconnect("触发低Y线保护，安全下线。");
            return;
        }
        if (logoutOnFull.get() && isInventoryFull()) {
            disconnect("所有背包空间已满，安全下线。");
            return;
        }

        // 2. 延迟计数器（给发包和方块更新留出反应时间）
        if (tickDelay > 0) {
            tickDelay--;
            return;
        }

        // 3. 核心状态机逻辑
        switch (currentState) {
            case GET_TARGET:
                targetShipPos = getNextShipPos(); // 调用用户自实现的方法
                if (targetShipPos == null) {
                    ChatUtils.warning("未找到下一个末地船坐标，模块自动关闭。");
                    toggle();
                    return;
                }
                currentState = State.TAKE_OFF;
                break;

            case TAKE_OFF:
                if (!Via.isFallFlying(mc)) {
                    // 模拟起跳并开启 ElytraFly
                    mc.options.jumpKey.setPressed(true);
                    ElytraFly elytraFly = Modules.get().get(ElytraFly.class);
                    if (!elytraFly.isActive()) elytraFly.toggle();
                } else {
                    mc.options.jumpKey.setPressed(false);

                    // 【新增变动】检查是否达到巡航高度，未达到则使用烟花推进
                    if (mc.player.getY() < cruiseY.get()) {
                        FindItemResult firework = InvUtils.findInHotbar(Items.FIREWORK_ROCKET);
                        if (firework.isHotbar()) {
                            InvUtils.swap(firework.slot(), false);
                            mc.interactionManager.interactItem(mc.player, Hand.MAIN_HAND);
                            tickDelay = 25; // 限制烟花使用频率
                        } else {
                            ChatUtils.warning("快捷栏缺少烟花，无法继续爬升！强行进入巡航。");
                            currentState = State.FLYING;
                        }
                    } else {
                        currentState = State.FLYING;
                    }
                }
                break;
            case FLYING:
                if (targetShipPos == null) {
                    currentState = State.GET_TARGET;
                    return;
                }
                // 自动对准目标 XZ 轴调整 Yaw
                double diffX = targetShipPos.getX() + 0.5 - mc.player.getX();
                double diffZ = targetShipPos.getZ() + 0.5 - mc.player.getZ();
                float targetYaw = (float) Math.toDegrees(Math.atan2(diffZ, diffX)) - 90;
                mc.player.setYaw(targetYaw);
                startPitch40();

                double horizontalDistSq = diffX * diffX + diffZ * diffZ;

                // 【新增变动】当水平距离目标点小于 80 格（80*80=6400）时，在空中提前检索物品框
                if (horizontalDistSq < 6400) {
                    ItemFrameEntity frame = null;
                    // 遍历全局实体，寻找区块已经加载出来的物品框
                    for (Entity entity : mc.world.getEntities()) {
                        if (entity instanceof ItemFrameEntity) {
                            frame = (ItemFrameEntity) entity;
                            break;
                        }
                    }

                    if (frame != null) {
                        // 如果有物品框但里面没有鞘翅 -> 直接放弃，去下一个末地船
                        if (frame.getHeldItemStack().getItem() != Items.ELYTRA) {
                            ChatUtils.info("空中检测：该末地船无鞘翅，直接跳过！");
                            currentState = State.GET_TARGET;
                            return;
                        } else {
                            // 如果有鞘翅 -> 精准修正目标点为物品框的正上方（保持当前巡航高度）
                            targetShipPos = new BlockPos(frame.getBlockPos().getX(), targetShipPos.getY(), frame.getBlockPos().getZ());
                        }
                    }
                }

                // 判断是否到达目标正上方（水平距离小于 3 格）
                if (horizontalDistSq < 9) {
                    // 关闭飞行，执行自由落体式降落
                    ElytraFly elytraFly = Modules.get().get(ElytraFly.class);
                    if (elytraFly.isActive()) elytraFly.toggle();
                    currentState = State.DIG_DOWN;
                }
                break;

            case DIG_DOWN:
                // 落地后直接往脚底下挖
                ItemFrameEntity loadedFrame = findItemFrame();
                // 挖到能感知到物品框，或者已经到达藏宝室常规高度（Y=55附近）为止
                if (loadedFrame != null && Math.abs(mc.player.getY() - loadedFrame.getY()) < 4) {
                    currentState = State.CHECK_FRAME;
                    break;
                }
                if (mc.player.getY() <= 50) { // 保底机制：挖得太深还没找到就直接去判断
                    currentState = State.CHECK_FRAME;
                    break;
                }

                BlockPos blockUnderFeet = mc.player.getBlockPos().down();
                if (!mc.world.getBlockState(blockUnderFeet).isAir()) {
                    FindItemResult pickaxe = InvUtils.findInHotbar(Items.NETHERITE_PICKAXE, Items.DIAMOND_PICKAXE);
                    InvUtils.swap(pickaxe.slot(), false);
                    BlockUtils.breakBlock(blockUnderFeet, true);
                    tickDelay = 2; // 挖掘冷却
                }
                break;

            case CHECK_FRAME:
                ItemFrameEntity frame = findItemFrame();
                // 如果附近有加载出的物品框，且里面没有鞘翅 -> 说明已被拿，直接跳走
                if (frame != null && frame.getHeldItemStack().getItem() != Items.ELYTRA) {
                    ChatUtils.info("该末地船无鞘翅，准备前往下一处。");
                    currentState = State.ESCAPE;
                } else if (frame != null && frame.getHeldItemStack().getItem() == Items.ELYTRA) {
                    currentState = State.LOOT;
                } else {
                    // 如果到这一步由于未知原因连框都没找到，保守起见直接尝试脱离
                    currentState = State.ESCAPE;
                }
                break;

            case LOOT:
                ItemFrameEntity harvestFrame = findItemFrame();
                if (harvestFrame != null) {
                    // 打掉展示框上的物品
                    mc.interactionManager.attackEntity(mc.player, harvestFrame);
                    tickDelay = 15; // 等待 0.75 秒让物品吸入背包
                }
                currentState = State.PLACE_SHULKER;
                break;

            case PLACE_SHULKER:
//                FindItemResult shulker = InvUtils.findInHotbar(item -> item instanceof BlockItem && ((BlockItem) item).getBlock() instanceof ShulkerBoxBlock);
//                if (!shulker.isHotbar()) {
//                    ChatUtils.error("快捷栏中缺少潜影盒！直接尝试存放末影箱。");
//                    currentState = State.PLACE_ECHEST;
//                    return;
//                }
//                targetInteractPos = mc.player.getBlockPos().frontTopLayer(mc.world); // 寻找前方可放置位置
//                BlockUtils.place(targetInteractPos, shulker, true, 0);
                tickDelay = 5;
                currentState = State.OPEN_SHULKER;
                break;

            case OPEN_SHULKER:
                if (targetInteractPos != null) {
                    interactBlock(targetInteractPos);
                    tickDelay = 10;
                    currentState = State.FILL_SHULKER;
                }
                break;

            case FILL_SHULKER:
                if (mc.player.currentScreenHandler instanceof ShulkerBoxScreenHandler) {
                    // 寻找到背包里的鞘翅并移动到潜影盒里
                    FindItemResult elytra = InvUtils.find(Items.ELYTRA);
                    if (elytra.found()) {
                        InvUtils.shiftClick().slot(elytra.slot()); // 放入容器
                    }
                    mc.player.closeHandledScreen();
                    tickDelay = 5;
                    currentState = State.BREAK_SHULKER;
                }
                break;

            case BREAK_SHULKER:
                if (targetInteractPos != null) {
                    FindItemResult tool = InvUtils.findInHotbar(Items.NETHERITE_PICKAXE, Items.DIAMOND_PICKAXE);
                    InvUtils.swap(tool.slot(), false);
                    BlockUtils.breakBlock(targetInteractPos, true);
                    tickDelay = 15; // 等待掉落物拾取
                    currentState = State.PLACE_ECHEST;
                }
                break;

            case PLACE_ECHEST:
                FindItemResult eChest = InvUtils.findInHotbar(Blocks.ENDER_CHEST.asItem());
                if (!eChest.isHotbar()) {
                    ChatUtils.error("快捷栏没有末影箱！直接进入脱离阶段。");
                    currentState = State.ESCAPE;
                    return;
                }
//                targetInteractPos = mc.player.getBlockPos().frontTopLayer(mc.world);
                BlockUtils.place(targetInteractPos, eChest, true, 0);
                tickDelay = 5;
                currentState = State.OPEN_ECHEST;
                break;

            case OPEN_ECHEST:
                if (targetInteractPos != null) {
                    interactBlock(targetInteractPos);
                    tickDelay = 10;
                    currentState = State.FILL_ECHEST;
                }
                break;

            case FILL_ECHEST:
                if (mc.player.currentScreenHandler instanceof GenericContainerScreenHandler) {
                    // 把刚刚装了鞘翅的潜影盒存入末影箱
//                    FindItemResult boxedShulker = InvUtils.find(item -> item instanceof BlockItem && ((BlockItem) item).getBlock() instanceof ShulkerBoxBlock);
//                    if (boxedShulker.found()) {
//                        InvUtils.shiftClick().slot(boxedShulker.slot());
//                    }
                    mc.player.closeHandledScreen();
                    tickDelay = 5;
                    currentState = State.BREAK_ECHEST;
                }
                break;

            case BREAK_ECHEST:
                if (targetInteractPos != null) {
                    // 必须用精准采集镐子破卡，Meteor的工具选择通常会自动判断，这里强制切到镐子
                    FindItemResult silkTouchPick = InvUtils.findInHotbar(Items.NETHERITE_PICKAXE, Items.DIAMOND_PICKAXE);
                    InvUtils.swap(silkTouchPick.slot(), false);
                    BlockUtils.breakBlock(targetInteractPos, true);
                    tickDelay = 15;
                    currentState = State.ESCAPE;
                }
                break;

            case ESCAPE:
                // 往头顶开掘，直到重见天日（或者达到能安全起飞的高度）
                BlockPos blockAboveHead = mc.player.getBlockPos().up(2);
                if (!mc.world.isSkyVisible(blockAboveHead) && blockAboveHead.getY() < 120) {
                    FindItemResult pick = InvUtils.findInHotbar(Items.NETHERITE_PICKAXE, Items.DIAMOND_PICKAXE);
                    InvUtils.swap(pick.slot(), false);
                    BlockUtils.breakBlock(blockAboveHead, true);
                    tickDelay = 2;
                } else {
                    // 已经回到开阔区域，重置状态，寻找下一个目标开启循环
                    currentState = State.GET_TARGET;
                }
                break;
        }
    }

    // --- 留空方法：由用户自行编写地图种子/坐标查询算法 ---
    private BlockPos getNextShipPos() {
        // TODO: 在这里实现你自己的基于 Seed 运算最近未访问末地船的算法
        // 返回末地船围墙或中心点上方的坐标即可 (例如: return new BlockPos(x, 100, z);)
        return null;
    }

    // --- 辅助工具函数 ---
    private ItemFrameEntity findItemFrame() {
        for (Entity entity : mc.world.getEntities()) {
            if (entity instanceof ItemFrameEntity && mc.player.distanceTo(entity) < 7) {
                return (ItemFrameEntity) entity;
            }
        }
        return null;
    }

    private boolean isInventoryFull() {
        for (int i = 0; i < mc.player.getInventory().size(); i++) {
            if (mc.player.getInventory().getStack(i).isEmpty()) {
                return false;
            }
        }
        return true;
    }

    private void interactBlock(BlockPos pos) {
        Vec3d hitVec = new Vec3d(pos.getX() + 0.5, pos.getY() + 0.5, pos.getZ() + 0.5);
        BlockHitResult hitResult = new BlockHitResult(hitVec, Direction.UP, pos, false);
        mc.interactionManager.interactBlock(mc.player, Hand.MAIN_HAND, hitResult);
    }

    private void disconnect(String reason) {
        if (mc.getNetworkHandler() != null) {
            mc.getNetworkHandler().getConnection().disconnect(Text.literal("[鞘翅进货] " + reason));
        }
        toggle();
    }


    private void startPitch40() {
        ElytraFly elytraFly = Modules.get().get(ElytraFly.class);
        elytraFly.flightMode.set(ElytraFlightModes.Pitch40);
        elytraFly.pitch40lowerBounds.set(180D);
        elytraFly.pitch40upperBounds.set(220D);
        if (!elytraFly.isActive()) {
            elytraFly.toggle();
        }
    }
}
