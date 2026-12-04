package com.github.mikumiku.addon.modules;

import com.github.mikumiku.addon.BaseModule;
import com.github.mikumiku.addon.util.BagUtil;
import com.github.mikumiku.addon.util.Rotation;
import com.github.mikumiku.addon.util.RotationManager;
import meteordevelopment.meteorclient.events.world.TickEvent;
import meteordevelopment.meteorclient.settings.BoolSetting;
import meteordevelopment.meteorclient.settings.IntSetting;
import meteordevelopment.meteorclient.settings.Setting;
import meteordevelopment.meteorclient.settings.SettingGroup;
import meteordevelopment.meteorclient.utils.player.InvUtils;
import meteordevelopment.orbit.EventHandler;
import net.minecraft.component.type.ItemEnchantmentsComponent;
import net.minecraft.enchantment.Enchantment;
import net.minecraft.enchantment.Enchantments;
import net.minecraft.entity.EquipmentSlot;
import net.minecraft.item.ExperienceBottleItem;
import net.minecraft.item.ItemStack;
import net.minecraft.network.packet.c2s.play.PlayerInteractItemC2SPacket;
import net.minecraft.registry.Registries;
import net.minecraft.registry.entry.RegistryEntry;
import net.minecraft.util.Hand;

import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

public class AutoXP extends BaseModule {

    // 自动启停阈值（耐久比例）：低于开始阈值开始修复，高于停止阈值暂停
    private static final double AUTO_START_THRESHOLD = 0.10;
    private static final double AUTO_STOP_THRESHOLD = 0.90;

    // 设置组
    private final SettingGroup sgGeneral = settings.getDefaultGroup();

    // 多任务设置
    private final Setting<Boolean> multiTask = sgGeneral.add(new BoolSetting.Builder()
        .name("使用物品时也丢")
        .description("在使用物品时也允许丢经验瓶")
        .defaultValue(false)
        .build());

    // 延迟设置
    private final Setting<Integer> delay = sgGeneral.add(new IntSetting.Builder()
        .name("延迟")
        .description("丢经验瓶之间的延迟（tick）")
        .defaultValue(1)
        .min(1)
        .sliderMax(20)
        .build());

    // 每次丢瓶数量
    private final Setting<Integer> bottlesPerTick = sgGeneral.add(new IntSetting.Builder()
        .name("每次丢瓶数量")
        .description("每个tick丢出的经验瓶数量")
        .defaultValue(1)
        .min(1)
        .sliderMax(64)
        .build());

    // 耐久度检查
    private final Setting<Boolean> durabilityCheck = sgGeneral.add(new BoolSetting.Builder()
        .name("满耐久禁用")
        .description("检查装备和手持物品的耐久度，如果满耐久则自动禁用")
        .defaultValue(true)
        .build());

    // 仅在满耐久时启用
    private final Setting<Boolean> onlyFullDurability = sgGeneral.add(new BoolSetting.Builder()
        .name("仅满耐久时启用")
        .description("只有在装备满耐久时才启用丢经验瓶")
        .defaultValue(false)
        .build()
    );

    // 自动启停
    private final Setting<Boolean> autoStartStop = sgGeneral.add(new BoolSetting.Builder()
        .name("自动启停")
        .description("启用后永不禁用模块：装备耐久低于10%开始丢经验瓶，修复到90%以上暂停，直到再次低于10%")
        .defaultValue(false)
        .build()
    );

    // 自动维修装备
    private final Setting<Boolean> autoRepairEquip = sgGeneral.add(new BoolSetting.Builder()
        .name("自动维修装备")
        .description("背包里有非满耐久且带经验修补的装备时，自动换到对应装备栏槽位，靠丢经验瓶进行维修")
        .defaultValue(false)
        .build()
    );

    // 内部状态
    private int delayTimer = 0;
    private boolean autoRepairing = false;
    private boolean noBottlesWarned = false;
    private int equipSwapTimer = 0;
    private AtomicInteger xpBottleCount = new AtomicInteger(0);

    public AutoXP() {
        super(BaseModule.CATEGORY_MIKU_COMBAT, "XP自动丢", "自动丢经验瓶修装备");
    }

    @Override
    public void onActivate() {
        super.onActivate();
        delayTimer = 0;
        autoRepairing = false;
        equipSwapTimer = 0;
        updateXPBottleCount();
    }

    @Override
    public String getInfoString() {
        return String.valueOf(xpBottleCount.get());
    }

    @EventHandler
    private void onTick(TickEvent.Post event) {
        if (mc.player == null || mc.world == null) return;

        // 更新经验瓶数量
        updateXPBottleCount();

        // 自动启停：滞回状态机，永不禁用模块
        if (autoStartStop.get()) {
            updateAutoRepairState();
        }

        // 自动维修装备：把背包里待修的装备换到对应装备栏，让经验瓶能修到它
        if (autoRepairEquip.get()) {
            handleEquipmentRepairSwap();
        }

        // 延迟检查
        if (delayTimer > 0) {
            delayTimer--;
            return;
        }

        // 多任务检查
        if (mc.player.isUsingItem() && !multiTask.get()) {
            return;
        }

        // 自动启停暂停中：等待耐久再次降低
        if (autoStartStop.get() && !autoRepairing) {
            return;
        }

        // 检查是否有经验瓶
        if (xpBottleCount.get() <= 0) {
            // 自动启停模式下只提示，不禁用模块，等玩家补充经验瓶后自动恢复
            if (autoStartStop.get()) {
                warnOnceNoBottles();
                return;
            }
            error("没有经验瓶，禁用模块");
            toggle();
            return;
        }

        // 耐久度检查（非自动启停模式）
        if (!autoStartStop.get() && durabilityCheck.get()) {
            boolean itemsFullDurability = areItemsFullDurability();

            if (onlyFullDurability.get()) {
                // 仅在满耐久时启用模式
                if (!itemsFullDurability) {
                    return;
                }
            } else {
                // 满耐久时禁用模式（自动维修模式下，背包仍有待修装备则不禁用）
                if (itemsFullDurability) {
                    info("所有装备耐久度已满，禁用模块");
                    toggle();
                    return;
                }
            }
        }

        // 查找经验瓶
        int slot = findXPBottleSlot();
        if (slot == -1) {
            error("背包中没有找到经验瓶，禁用模块");
            toggle();
            return;
        }

        // 切换到经验瓶
        BagUtil.doSwap(slot);

        // 旋转
        RotationManager.getInstance().register(new Rotation(mc.player.getYaw(), 90.0f));

        // 丢经验瓶
        throwXPBottles();

        BagUtil.doSwap(slot);

        // 重置延迟
        delayTimer = delay.get();
    }

    /**
     * 自动维修装备：遍历四个装备栏槽位，若该槽位当前装备不需要维修（满耐久 / 无经验修补 / 空），
     * 就从背包里找一件同槽位、带经验修补且未满耐久的装备换上，使其能吃到经验瓶进行维修。
     */
    private void handleEquipmentRepairSwap() {
        if (mc.currentScreen != null) return;

        EquipmentSlot[] slots = {
            EquipmentSlot.HEAD,
            EquipmentSlot.CHEST,
            EquipmentSlot.LEGS,
            EquipmentSlot.FEET
        };

        for (EquipmentSlot slot : slots) {
            ItemStack equipped = mc.player.getEquippedStack(slot);
            // 当前装备正需要维修，保持它继续吃经验
            if (needsRepair(equipped)) continue;

            int candidate = findBackpackRepairItem(slot);
            if (candidate != -1) {
                InvUtils.move().from(candidate).toArmor(armorIndex(slot));
                info("自动维修：已将背包中的装备换入装备栏维修");
                return;
            }
        }
    }

    /**
     * 判断一个物品是否需要维修：非空、可损坏、带经验修补且耐久未满
     */
    private boolean needsRepair(ItemStack stack) {
        if (stack.isEmpty()) return false;
        if (stack.getMaxDamage() <= 0) return false;
        return hasMending(stack) && stack.getDamage() > 0;
    }

    /**
     * 按背包（含快捷栏，索引 0-35）顺序，查找第一件属于目标槽位、需要维修的装备；无则 -1
     */
    private int findBackpackRepairItem(EquipmentSlot target) {
        for (int i = 0; i < 36; i++) {
            ItemStack stack = mc.player.getInventory().getStack(i);
            if (needsRepair(stack) && getSlotForItem(stack) == target) {
                return i;
            }
        }
        return -1;
    }

    /**
     * 获取装备对应的装备栏槽位（头盔 / 胸甲 / 护腿 / 靴子），非护甲类返回 null。
     * 直接按物品 ID 写死判定（参考 PlayerAlert）。
     */
    private EquipmentSlot getSlotForItem(ItemStack stack) {
        String id = Registries.ITEM.getId(stack.getItem()).getPath();
        if (id.endsWith("_helmet") || id.equals("turtle_helmet") || id.equals("armadillo_scute")) {
            return EquipmentSlot.HEAD;
        }
        if (id.endsWith("_chestplate") || id.equals("elytra")) {
            return EquipmentSlot.CHEST;
        }
        if (id.endsWith("_leggings")) {
            return EquipmentSlot.LEGS;
        }
        if (id.endsWith("_boots")) {
            return EquipmentSlot.FEET;
        }
        return null;
    }

    /**
     * Meteor 装备栏索引映射：0=FEET，1=LEGS，2=CHEST，3=HEAD
     */
    private int armorIndex(EquipmentSlot slot) {
        return switch (slot) {
            case FEET -> 0;
            case LEGS -> 1;
            case CHEST -> 2;
            case HEAD -> 3;
            default -> -1;
        };
    }

    /**
     * 背包中是否存在需要维修（带经验修补且未满耐久）的护甲件。
     * 只统计能被换进装备栏维修的头盔/胸甲/护腿/靴子，排除镐、剑等无法自动维修的工具，
     * 否则会因背包里残留一件破损修补工具而导致装备修满后仍一直丢经验瓶。
     */
    private boolean hasBackpackMendingToRepair() {
        for (int i = 0; i < 36; i++) {
            ItemStack stack = mc.player.getInventory().getStack(i);
            if (getSlotForItem(stack) != null && needsRepair(stack)) {
                return true;
            }
        }
        return false;
    }

    /**
     * 更新自动启停状态（滞回逻辑）：
     * 有装备耐久低于10%时开始修复，全部修复到90%以上时暂停
     */
    private void updateAutoRepairState() {
        double lowestRatio = getLowestDurabilityRatio();

        if (!autoRepairing && lowestRatio < AUTO_START_THRESHOLD) {
            autoRepairing = true;
            info("有装备耐久低于10%，开始修复");
        } else if (autoRepairing && lowestRatio >= AUTO_STOP_THRESHOLD) {
            autoRepairing = false;
            info("所有装备耐久已超过90%，暂停修复");
        }
    }

    /**
     * 获取所有带经验修补附魔的物品中最低的耐久比例
     * 空手或无经验修补物品返回1.0（视为不需要修复）
     */
    private double getLowestDurabilityRatio() {
        double lowest = 1.0;

        List<ItemStack> items = Arrays.asList(
            mc.player.getMainHandStack(),
            mc.player.getOffHandStack(),
            mc.player.getEquippedStack(EquipmentSlot.HEAD),
            mc.player.getEquippedStack(EquipmentSlot.CHEST),
            mc.player.getEquippedStack(EquipmentSlot.LEGS),
            mc.player.getEquippedStack(EquipmentSlot.FEET)
        );

        for (ItemStack stack : items) {
            if (stack.isEmpty()) continue;
            // 只关心有经验修补的物品，其他物品经验瓶修不了
            if (!hasMending(stack)) continue;

            int maxDamage = stack.getMaxDamage();
            if (maxDamage <= 0) continue;

            double ratio = 1.0 - (double) stack.getDamage() / maxDamage;
            if (ratio < lowest) {
                lowest = ratio;
            }
        }

        return lowest;
    }

    /**
     * 没有经验瓶提示（只提示一次，直到重新找到经验瓶）
     */
    private void warnOnceNoBottles() {
        if (xpBottleCount.get() <= 0) {
            if (!noBottlesWarned) {
                warning("没有经验瓶，等待补充...");
                noBottlesWarned = true;
            }
        } else {
            noBottlesWarned = false;
        }
    }

    /**
     * 更新经验瓶数量
     */
    private void updateXPBottleCount() {
        int count = 0;

        for (int i = 0; i < 36; i++) {
            ItemStack stack = mc.player.getInventory().getStack(i);
            if (stack.getItem() instanceof ExperienceBottleItem) {
                count += stack.getCount();
            }
        }
        xpBottleCount.set(count);
    }

    /**
     * 查找经验瓶槽位
     */
    private int findXPBottleSlot() {

        return BagUtil.findItemInventorySlot(stack -> stack.getItem() instanceof ExperienceBottleItem);
    }

    /**
     * 丢经验瓶
     */
    private void throwXPBottles() {
        int bottlesToThrow = Math.min(bottlesPerTick.get(), xpBottleCount.get());

        for (int i = 0; i < bottlesToThrow; i++) {
            // 发送使用物品包
            BaseModule.sendSequencedPacket(id -> new PlayerInteractItemC2SPacket(Hand.MAIN_HAND, id, mc.player.getYaw(), mc.player.getPitch()));
            // 挥手
            mc.player.swingHand(Hand.MAIN_HAND);
        }
    }

    /**
     * 检查所有物品是否满耐久
     */
    private boolean areItemsFullDurability() {
        // 自动维修模式下，背包里仍有待修装备则视为未满耐久，避免误禁用模块
        if (autoRepairEquip.get() && hasBackpackMendingToRepair()) {
            return false;
        }

        // 检查主手和副手
        if (!isItemFullDurability(mc.player.getMainHandStack()) ||
            !isItemFullDurability(mc.player.getOffHandStack())) {
            return false;
        }

        ItemStack head = mc.player.getEquippedStack(EquipmentSlot.HEAD);
        ItemStack chest = mc.player.getEquippedStack(EquipmentSlot.CHEST);
        ItemStack legs = mc.player.getEquippedStack(EquipmentSlot.LEGS);
        ItemStack feet = mc.player.getEquippedStack(EquipmentSlot.FEET);

        ItemStack[] items = {head, chest, legs, feet};

        // 检查盔甲
        for (ItemStack stack : items) {
            if (!isItemFullDurability(stack)) {
                return false;
            }
        }

        return true;
    }

    /**
     * 检查单个物品是否满耐久
     */
    private boolean isItemFullDurability(ItemStack stack) {
        if (stack.isEmpty()) {
            return true;
        }

        // 如果没有经验修补，认为不需要修复
        if (!hasMending(stack)) {
            return true;
        }

        int maxDamage = stack.getMaxDamage();
        int currentDamage = stack.getDamage();

        // 检查是否满耐久（损伤为0或物品无法损坏）
        return currentDamage == 0 || maxDamage == 0;
    }

    /**
     * 检查物品是否有经验修补附魔
     */
    private boolean hasMending(ItemStack stack) {
        ItemEnchantmentsComponent enchantments = stack.getEnchantments();

        for (RegistryEntry<Enchantment> entry : enchantments.getEnchantments()) {
            if (entry.matchesId(Enchantments.MENDING.getValue())) {
                return true;
            }
        }

        return false;
    }
}
