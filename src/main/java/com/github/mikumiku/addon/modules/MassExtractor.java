package com.github.mikumiku.addon.modules;

import baritone.api.BaritoneAPI;
import baritone.api.IBaritone;
import baritone.api.Settings;
import com.github.mikumiku.addon.BaseModule;
import com.github.mikumiku.addon.util.ScanData;
import com.github.mikumiku.addon.util.Via;
import meteordevelopment.meteorclient.events.meteor.KeyEvent;
import meteordevelopment.meteorclient.events.render.Render3DEvent;
import meteordevelopment.meteorclient.events.world.TickEvent;
import meteordevelopment.meteorclient.renderer.ShapeMode;
import meteordevelopment.meteorclient.settings.*;
import meteordevelopment.meteorclient.utils.Utils;
import meteordevelopment.meteorclient.utils.misc.Keybind;
import meteordevelopment.meteorclient.utils.misc.input.KeyAction;
import meteordevelopment.meteorclient.utils.player.FindItemResult;
import meteordevelopment.meteorclient.utils.player.InvUtils;
import meteordevelopment.meteorclient.utils.player.Rotations;
import meteordevelopment.meteorclient.utils.render.color.SettingColor;
import meteordevelopment.meteorclient.utils.world.BlockUtils;
import meteordevelopment.orbit.EventHandler;
import net.minecraft.block.Block;
import net.minecraft.block.Blocks;
import net.minecraft.block.ShulkerBoxBlock;
import net.minecraft.component.DataComponentTypes;
import net.minecraft.enchantment.Enchantments;
import net.minecraft.entity.ItemEntity;
import net.minecraft.item.BlockItem;
import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.registry.Registries;
import net.minecraft.registry.tag.BlockTags;
import net.minecraft.screen.ScreenHandler;
import net.minecraft.screen.slot.Slot;
import net.minecraft.screen.slot.SlotActionType;
import net.minecraft.text.Text;
import net.minecraft.util.Hand;
import net.minecraft.util.hit.BlockHitResult;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Box;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.Vec3d;
import net.minecraft.world.chunk.ChunkStatus;
import org.lwjgl.glfw.GLFW;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.List;

/**
 * Foreman MassExtractor —— 面向无政府（anarchy）服务器的 AFK 批量单方块挖掘机（Minecraft 1.21.4）。
 * <p>
 * 设计目标：
 * - 永不卡死。一切由一个扁平的有限状态机驱动；任何意外状况都会转入安全的
 * PAUSED 状态，而不是原地停滞。
 * - 挖矿本体是原版 Baritone 的 BuilderProcess.clearArea 采石场，每次只运行一个小子区域
 * （每个区块被划分为 clear-box-size 大小的单元格，机器人因此频繁换位、走回自己的
 * 掉落物上方收集它们），并以螺旋方式向外推进。clearArea 被框定在方框内且总是先破坏最近
 * 的方块，
 * 因此它不会跑去挖遥远的目标，还跳过了 MineProcess 在富集方块（深板岩/石头）上
 * 不堪重负的逐刻可见性射线检测。无需任何魔改版
 * Baritone——任何 Baritone（包括 Meteor 自带的那个）都能工作。
 * - 背包装满时执行一次存储循环：放置末影箱、取出一个
 * 空潜影盒、把它装满、收回、存回末影箱、补充镐子，然后
 * 收回末影箱并继续挖矿。
 * <p>
 * 防脱机安全（DESYNC SAFETY）：每一个会产生数据包的动作（丢弃物品、快捷栏切换、放置方块、
 * 打开/关闭容器、槽位转移、破坏方块）都发生在自己独立的刻上，随后是
 * {@code action-delay} 等待。绝不在单个刻内连发多个数据包。
 * 正是这一点防止机器人在高延迟的无政府服务器连接
 * （2b2t 等）上跑得比服务器快——同刻的数据包爆发会导致客户端与服务端脱机。
 */
public class MassExtractor extends BaseModule {
    /**
     * SLF4J 日志器——调试输出会以 "(Foreman)" 前缀写入游戏的 latest.log。
     */
    private static final Logger LOG = LoggerFactory.getLogger("采矿");

    private final SettingGroup sgGeneral = settings.getDefaultGroup();
    private final SettingGroup sgArea = settings.createGroup("区域");
    private final SettingGroup sgStorage = settings.createGroup("存储");
    private final SettingGroup sgDeposit = settings.createGroup("物资存放箱");
    private final SettingGroup sgTools = settings.createGroup("工具");
    private final SettingGroup sgSafety = settings.createGroup("安全");
    private final SettingGroup sgCave = settings.createGroup("洞穴处理");
    private final SettingGroup sgRender = settings.createGroup("渲染");

    // ---------------- 设置 ----------------

    private final Setting<List<Block>> mineBlocks = sgGeneral.add(new BlockListSetting.Builder()
        .name("目标方块")
        .description("你正在开采的目标方块——用于决定补充哪种工具（深层石/石头 → 镐，沙子/沙砾 → 铲子），以及用于调试日志中“选区内剩余目标”的计数。注意：无论如何，ClearArea（清理区域）模式会破坏选区内的所有方块；你真正保留的物品是由“保留物品（keep-items）”设置决定的，其他所有物资都会被当作垃圾丢弃。因此这只是工具提示，而不是挖矿过滤器。")
        .defaultValue(List.of(Blocks.DEEPSLATE, Blocks.DIAMOND_ORE, Blocks.DEEPSLATE_DIAMOND_ORE))
        .build()
    );

    private final Setting<List<Item>> keepItems = sgGeneral.add(new ItemListSetting.Builder()
        .name("保留物品")
        .description("真正需要保留、存入潜影盒并计入“背包已满”状态的掉落物——即挖矿的实际产出。不使用精准采集挖深层石会掉落深板岩碎石，所以它是默认项；同时也默认保留深层石，以防你使用了精准采集。任何不在此列表中的物品（如挖掘隧道时产生的泥土/石头）都将被视为垃圾。")
        .defaultValue(List.of(Items.COBBLED_DEEPSLATE, Items.DEEPSLATE, Items.TOTEM_OF_UNDYING,
            Items.FIREWORK_ROCKET, Items.ENDER_CHEST, Items.ENDER_PEARL, Items.END_CRYSTAL))
        .build()
    );
    private final Setting<List<Item>> keepInventoryItems = sgGeneral.add(new ItemListSetting.Builder()
        .name("背包保留物品")
        .description("需要保留“背包”的物品。")
        .defaultValue(List.of(
            Items.TOTEM_OF_UNDYING, Items.GOLDEN_APPLE, Items.GOLDEN_CARROT,
            Items.FIREWORK_ROCKET, Items.ENDER_CHEST, Items.ENDER_PEARL, Items.END_CRYSTAL,
            // 鞘翅 + 钻石装备（防具/工具/武器）
            Items.ELYTRA,
            Items.DIAMOND_HELMET, Items.DIAMOND_CHESTPLATE, Items.DIAMOND_LEGGINGS, Items.DIAMOND_BOOTS,
            Items.DIAMOND_SWORD,
            Items.DIAMOND_PICKAXE, Items.DIAMOND_AXE, Items.DIAMOND_SHOVEL, Items.DIAMOND_HOE,
            // 下界合金装备（防具/工具/武器）
            Items.NETHERITE_HELMET, Items.NETHERITE_CHESTPLATE, Items.NETHERITE_LEGGINGS, Items.NETHERITE_BOOTS,
            Items.NETHERITE_SWORD,
            Items.NETHERITE_PICKAXE, Items.NETHERITE_AXE, Items.NETHERITE_SHOVEL, Items.NETHERITE_HOE
        ))
        .build()
    );

    private final Setting<Integer> minYLevel = sgGeneral.add(new IntSetting.Builder()
        .name("最低 Y 高度")
        .description("绝对底线。Baritone 绝不会挖掘低于此 Y 坐标的地方，末影箱和潜影盒也绝不会放置在该高度以下——这样机器人就不会挖进基岩层并把自己卡死。请将其保持在基岩层上方（在 1.21.4 中约为 -59）。修改此项后请重新启用本模块，以便将新设置推送到 Baritone。")
        .defaultValue(-59)
        .min(-64).max(320)
        .sliderRange(-64, 120)
        .build()
    );

    private final Setting<Integer> actionDelay = sgGeneral.add(new IntSetting.Builder()
        .name("动作延迟")
        .description("在执行每一个独立动作（如丢弃、切换快捷栏、放置方块、打开/关闭容器、移动单格物品、破坏方块）后的等待刻数（Ticks）。每个动作都独立计算——绝不会产生瞬时动作爆发。数值越高 = 速度越慢，但在高延迟或卡顿的服务器（如 2b2t）上能极其有效地防止客户端与服务端脱机（Desync）。20 刻 = 1 秒。")
        .defaultValue(1)
        .min(0)
        .sliderRange(0, 60)
        .build()
    );

    private final Setting<Integer> delayJitter = sgGeneral.add(new IntSetting.Builder()
        .name("延迟抖动")
        .description("在每次动作等待中随机增加（最高达到此百分比）的延迟时间，使机器人的操作不像节拍器一样绝对规律。它只会增加等待时间（绝不会比设定的“动作延迟”快），因此不会导致脱机——纯粹是为了避免被反作弊的定时检测标记。0 = 关闭。")
        .defaultValue(40)
        .min(0).sliderRange(0, 150)
        .build()
    );

    private final Setting<Integer> clearBoxSize = sgGeneral.add(new IntSetting.Builder()
        .name("清理区块大小")
        .description("将每个区块划分为指定宽度（N×N 底面积，全高度）的子区块进行清理，而不是一次性大面积清理整个 16×16 的区块。清理完每个子区块后，机器人会重新定位到下一个，因此它会走回刚刚挖过的地面并捡起掉落物——这完美解决了机器人在原地大范围挖矿时导致物品超时刷新的问题。数值越小 = 收集越彻底，但速度越慢（需要更频繁地走动）。16 = 旧版逻辑（一次清空整个区块）；8 ≈ 每个区块分 4 份；4 ≈ 分 16 份。按区块生效，修改后会在进入下一个区块时应用。")
        .defaultValue(8)
        .min(2).max(16).sliderRange(2, 16)
        .build()
    );

    private final Setting<Double> miningReach = sgGeneral.add(new DoubleSetting.Builder()
        .name("挖掘触及范围")
        .description("Baritone 破坏方块时的最远触及范围——即它的 'blockReachDistance'，默认为 4.5。调低此值会让机器人在挖掘前站得离每个方块更近，这样当方块掉落时，机器人已经处于约 1 格的自动拾取范围内。由于物品拾取现在也由子区块完成后的“吸尘阶段”负责，此项不必再设置得过于激进。底线值为 2.7：低于该值会导致客户端十字准星的射线追踪经常错过较薄或偏移的方块（如栅栏、墙、玻璃板），从而无法触发挖掘，导致机器人每刻疯狂重发“开始破坏”指令并卡死区块。（无论如何，手动辅助破坏可以恢复此类卡死）。约 3.0 的收集效果就很理想。仅在模块激活时推送，关闭时恢复；修改后请重新启用模块。")
        .defaultValue(3.0)
        .min(2.7).max(4.5).sliderRange(2.7, 4.5)
        .build()
    );

    private final Setting<Boolean> collectDrops = sgGeneral.add(new BoolSetting.Builder()
        .name("收集掉落物")
        .description("在清理完每个子区块后，执行一次“吸尘”清扫：让机器人走向该区域内地上残留的每个目标物品（即在“保留物品”列表中的方块）并将其捡起，然后再前往下一个子区块——确保没有物资被刷新掉。无法及时够到的物品会被果断跳过，且整个清扫过程有时间上限，因此绝不会卡死。这是解决“战利品散落一地”最有效的机制。")
        .defaultValue(true)
        .build()
    );

    private final Setting<Integer> collectMaxSeconds = sgGeneral.add(new IntSetting.Builder()
        .name("最大收集秒数")
        .description("每个子区块执行“吸尘清扫”的时间上限。如果达到此时间后机器人仍在追逐掉落物（某些物品可能掉在了无法到达的地方），它将放弃剩余的物品并继续前进，防止少数卡住的物品拖死整个挖矿进程。如果你的子区块设得很大且总是遗留物资，请调高此值；如果你更想注重效率不想过多逗留，请调低此值。")
        .defaultValue(20)
        .min(2).max(120).sliderRange(5, 60)
        .visible(collectDrops::get)
        .build()
    );

    private final Setting<Boolean> verifyClears = sgGeneral.add(new BoolSetting.Builder()
        .name("验证清理结果")
        .description("在一个子区块完成（或卡死）后，扫描是否存在机器人本应清理却遗漏的实体方块——网络卡顿可能会导致 Baritone 误报区块已清空，或者在方块仍存留时便放弃挖掘。如果发现残留，在继续前进之前重新运行该子区块（最多重试 'clear-retries' 次），绝不留下任何残羹冷炙。基岩和机器人脚下的方块会被自动忽略，且有重试次数上限作为兜底，真正无法触及的方块绝不会导致死循环。该操作性能消耗极低，且只对卡顿服务器意义重大；若要无条件信任 Baritone 的首次清理，请关闭此项。")
        .defaultValue(true)
        .build()
    );

    private final Setting<Integer> clearRetries = sgGeneral.add(new IntSetting.Builder()
        .name("清理重试次数")
        .description("发现有残留方块的子区块，在被接受并跳过之前允许重新执行的次数。每次重试都会重新发布 clearArea 指令，让引发故障的网络卡顿有时间平息。数值越高 = 在卡顿服务器上清理得越彻底；受次数上限控制，绝不会导致卡死。")
        .defaultValue(2)
        .min(1).max(10).sliderRange(1, 6)
        .visible(verifyClears::get)
        .build()
    );

    // ----- 区域 -----

    private final Setting<Boolean> limitArea = sgArea.add(new BoolSetting.Builder()
        .name("限制区域")
        .description("将挖矿范围限制在一个有限区域内，而不是默认的无限向外螺旋推进。当整个预设区域被清空后，机器人会打包手里的物资并结束工作（停止运行，如果开启了“自动断开连接”则会下线）。划定区域也能彻底消除机器人迷路走失的风险。关闭 = 永远向外开采。")
        .defaultValue(false)
        .build()
    );

    private final Setting<AreaMode> areaMode = sgArea.add(new EnumSetting.Builder<AreaMode>()
        .name("区域模式")
        .description("定义有限区域的方式。ChunksFromStart（从起点计算区块）：基于你激活时的区块，根据指定的长度和宽度生成一个区块框——全程无需点击，完全自动化。要从你站立的地方向外挖一个正方形，请将宽长设为一致，并将锚点设为 Corner（角落）。CornerSelect（手动选对角）：右击两个方块以标记对角线（如同 Meteor 自带的 Excavator），带有实时选区渲染——精确到单个方块。")
        .defaultValue(AreaMode.ChunksFromStart)
        .visible(limitArea::get)
        .build()
    );

    private final Setting<AreaAnchor> areaAnchor = sgArea.add(new EnumSetting.Builder<AreaAnchor>()
        .name("区域锚点")
        .description("仅限“从起点计算”模式：选区相对于你激活时所在区块的位置。Center（中心）：你处于选区的正中央（适合“挖空我周围”）。Corner（角落）：你所在的区块作为选区的一角，选区向你面朝的方向延伸——即站在一个角落，看着目标区域，它就会挖空你面前的矩形地块。修改后请重新启用模块。")
        .defaultValue(AreaAnchor.Center)
        .visible(() -> limitArea.get() && areaMode.get() == AreaMode.ChunksFromStart)
        .build()
    );

    private final Setting<Integer> areaWidthChunks = sgArea.add(new IntSetting.Builder()
        .name("区域宽度 - 区块")
        .description("仅限“从起点计算”模式：沿 X 轴的区域大小，以区块为单位（1 区块 = 16 方块）。将其与长度设为相等即可得到正方形。基于你选择的锚点进行放置。修改后请重新启用模块。")
        .defaultValue(3)
        .min(1).max(32).sliderRange(1, 16)
        .visible(() -> limitArea.get() && areaMode.get() == AreaMode.ChunksFromStart)
        .build()
    );

    private final Setting<Integer> areaLengthChunks = sgArea.add(new IntSetting.Builder()
        .name("区域长度 - 区块")
        .description("仅限“从起点计算”模式：沿 Z 轴的区域大小，以区块为单位（1 区块 = 16 方块）。将其与宽度设为相等即可得到正方形。基于你选择的锚点进行放置。修改后请重新启用模块。")
        .defaultValue(3)
        .min(1).max(32).sliderRange(1, 16)
        .visible(() -> limitArea.get() && areaMode.get() == AreaMode.ChunksFromStart)
        .build()
    );

    private final Setting<Integer> areaLayerHeight = sgArea.add(new IntSetting.Builder()
        .name("分层高度")
        .description("仅限限制区域模式。以指定的方块高度为一层，自上而下逐层挖掘区域：机器人在降到下一层之前，会先横扫清理整个区域当前高度的切片（从一角到另一角）——从而绝不会出现某一列被挖穿到地底，而其他地方原封不动的情况。1 = 每次在全区域剥离一层方块（表面最平整 + 拾取效率最高，但走路最多）。设为 2 或更高时，在每一层切片内，机器人会就地自上而下挖掘最近的方块柱（你指定的高度），然后再走向下一列，而不是扁平扫荡——全区域横扫次数减少（速度更快），但移动前会深挖对应高度。将其设置为整个 Y 轴差值 (maxY-minY+1) 即可就地一挖到底。无限区域模式无法预先横扫无限的顶部，因此始终执行单区块全高清理。")
        .defaultValue(2)
        .min(1).max(64).sliderRange(1, 32)
        .visible(limitArea::get)
        .build()
    );

    private final Setting<Keybind> selectionBind = sgArea.add(new KeybindSetting.Builder()
        .name("选区按键")
        .description("仅限“手动选对角”模式：用于标记两个角落的按键。启用模块后，指向一个方块并按一次设定起点角，再按一次设定终点角；设定完毕后立即开始挖掘。默认为鼠标右键。")
        .defaultValue(Keybind.fromButton(GLFW.GLFW_MOUSE_BUTTON_RIGHT))
        .visible(() -> limitArea.get() && areaMode.get() == AreaMode.CornerSelect)
        .build()
    );

    private final Setting<Boolean> requireFullStacks = sgStorage.add(new BoolSetting.Builder()
        .name("要求满堆叠")
        .description("只有在主背包完全塞满时才开始存储循环——即每个目标物品都堆叠至 64，且没有多余的空位装新方块——确保潜影盒总是装满整组物资。占用槽位的保留物品（末影箱、备用盒子、工具、食物）不会阻塞此进程：触发条件纯粹是“无法再容纳哪怕一个目标方块”。关闭此项将退回宽松的“存储前预留空位”模式（可能会以非满组状态打包）。")
        .defaultValue(true)
        .build()
    );

    private final Setting<Integer> freeSlotsBeforeStore = sgStorage.add(new IntSetting.Builder()
        .name("存储前预留空位")
        .description("仅在关闭“要求满堆叠”时生效。当主背包（快捷栏上方的 27 个槽位）最多只剩这么多空位时，启动存储循环。此项计算的是空闲空间，而非占用空间——因此备用的末影箱、工具和食物不再会导致提前触发。快捷栏被完全排除在外（它专门预留为操作缓冲区）。1 = 留出一个槽位的余量；0 = 主背包全满后再存储。")
        .defaultValue(1)
        .min(0).max(26).sliderRange(0, 10)
        .visible(() -> !requireFullStacks.get())
        .build()
    );

    private final Setting<Boolean> dropJunk = sgStorage.add(new BoolSetting.Builder()
        .name("丢弃垃圾")
        .description("将不属于目标方块、工具、优质食物、末影箱或潜影盒的物品统统扔掉。每个“动作延迟”周期扔一件，防止爆发性丢物触发反作弊。")
        .defaultValue(true)
        .build()
    );

    private final Setting<Boolean> dropBadFood = sgStorage.add(new BoolSetting.Builder()
        .name("丢弃劣质食物")
        .description("同样将“有风险”的食物当垃圾扔掉：腐肉、蜘蛛眼、有毒/生的马铃薯与生鸡肉、河豚、紫颂果（带负面或传送效果），以及所有炖菜（蘑菇/兔子/甜菜/谜之炖菜——任何不可堆叠的食物）。正常食物（面包、熟肉、胡萝卜、金苹果等）会被保留供 AutoEat 使用。仅在开启“丢弃垃圾”时生效。")
        .defaultValue(true)
        .visible(dropJunk::get)
        .build()
    );

    private final Setting<Boolean> autoDisconnect = sgStorage.add(new BoolSetting.Builder()
        .name("自动断开连接")
        .description("当运行结束时——存储耗尽（没有空潜影盒可用，或末影箱本身已满）或有限的“限制区域”已彻底清空——自动从服务器下线。在上述情况下模块本身也会停止；此选项则是额外将你踢出游戏——非常适合长时间挂机，物资打包妥当后事了拂衣去。关闭 = 仅停止工作并保持在线。")
        .defaultValue(false)
        .build()
    );

    private final Setting<Integer> fillDelay = sgStorage.add(new IntSetting.Builder()
        .name("填充延迟")
        .description("向潜影盒内存放每组物品，以及储存装满的潜影盒之间的刻数（Ticks）间隔。容器槽位转移属于事务性操作，风险远低于世界方块/移动操作，因此该速度快于普通的“动作延迟”，以加速倾倒物资。仍然严格遵守每刻最多移动一次——绝无瞬发现象。延迟抖动会叠加在其上。")
        .defaultValue(1)
        .min(0).sliderRange(0, 20)
        .build()
    );

    // ----- 物资存放箱（可选） -----
    // 默认全部关闭：当存放目标为 EnderChest（末影箱）时，整个存储循环与最初版本完全一致
    // （把潜影盒装进随身携带的末影箱，塞满即停）。设置一种箱子模式后，还会将满载的
    // 潜影盒送往基地固定的双箱，并可（可选）在那里补货空盒，实现近乎无限的挂机。

    private final Setting<DepositTarget> depositTarget = sgDeposit.add(new EnumSetting.Builder<DepositTarget>()
        .name("物资存放目标")
        .description("满载潜影盒的最终归宿。EnderChest（末影箱，默认）：将满潜影盒存入你携带的末影箱，塞满即止（适合“只想随便挖几箱”）。DepositChests（存放箱）：末影箱将化身野外缓冲区——从中取出空盒并将满盒存回，逻辑不变；但一旦空盒子耗尽，机器人会将满盒运送至最近标记的“存放箱”倾倒，再从独立的补给箱中提取空盒，随后重返矿场——实现将物资成吨运回基地的近乎无限循环。挖矿时，满潜影盒绝不会占用你的随身背包。EnderChestThenChests：同 DepositChests（为兼容老版本保留）。")
        .defaultValue(DepositTarget.EnderChest)
        .build()
    );

    private final Setting<List<String>> depositChests = sgDeposit.add(new StringListSetting.Builder()
        .name("物资存放箱列表")
        .description("满载潜影盒的卸货坐标——格式为 \"x y z\"（每行一个）。可以在游戏中准星对准箱子按下绑定的标记键添加，也可手动输入。机器人会倾倒进最近的箱子，若已满或被遮挡则顺延至下一个。数据跨运行保存——一次建好基地，终身受用。")
        .visible(() -> depositTarget.get() != DepositTarget.EnderChest)
        .build()
    );

    private final Setting<Keybind> markDepositBind = sgDeposit.add(new KeybindSetting.Builder()
        .name("标记存放箱按键")
        .description("准星瞄准一个箱子并按下此键，将其坐标加入“物资存放箱”（卸货点）列表。在模块开启期间随时可用；自动忽略重复添加。默认按键：K。")
        .defaultValue(Keybind.fromKey(GLFW.GLFW_KEY_K))
        .visible(() -> depositTarget.get() != DepositTarget.EnderChest)
        .build()
    );

    // （没有“存满 N 个潜影盒后再出发”的设置：末影箱本身就是野外缓冲区，所以只要里面的空潜影盒耗尽就会触发行程
    // ——也就是说，单次批量大小取决于你在末影箱里囤了多少空潜影盒 / 每次行程补多少个。参见“单次行程补盒数”。）

    private final Setting<Boolean> refillEmpties = sgDeposit.add(new BoolSetting.Builder()
        .name("补充空潜影盒")
        .description("在存放行程中，卸下满载潜影盒后，同样造访“补给箱”并提取一批全新的空潜影盒，让机器人能继续打包。这就是让运行趋于无限的灵魂所在。关闭 = 仅卸货，当你出发时带的空潜影盒耗尽时挂机结束。")
        .defaultValue(true)
        .visible(() -> depositTarget.get() != DepositTarget.EnderChest)
        .build()
    );

    private final Setting<List<String>> supplyChests = sgDeposit.add(new StringListSetting.Builder()
        .name("补给箱列表")
        .description("提取空潜影盒的地方——必须与存放箱独立的箱子，坐标格式为 \"x y z\"。请在这些箱子里屯满备用的空潜影盒。在行程中，机器人会在最近的存放箱卸货，然后走向最近的补给箱提取空盒。使用相应的按键标记它们。仅在开启“补充空潜影盒”时生效。")
        .visible(() -> depositTarget.get() != DepositTarget.EnderChest && refillEmpties.get())
        .build()
    );

    private final Setting<Keybind> markSupplyBind = sgDeposit.add(new KeybindSetting.Builder()
        .name("标记补给箱按键")
        .description("准星瞄准一个箱子并按下此键，将其坐标加入“补给箱”（拿空盒子的地方）列表。在模块开启期间随时可用；自动忽略重复添加。默认按键：L。")
        .defaultValue(Keybind.fromKey(GLFW.GLFW_KEY_L))
        .visible(() -> depositTarget.get() != DepositTarget.EnderChest && refillEmpties.get())
        .build()
    );

    private final Setting<Integer> emptiesPerTrip = sgDeposit.add(new IntSetting.Builder()
        .name("单次行程补盒数")
        .description("每次存放行程中，从补给箱抓取的空潜影盒数量（当开启补充时）。空潜影盒不可堆叠，因此每个都会占用箱子和背包的一个格子。")
        .defaultValue(6)
        .min(1).max(27).sliderRange(1, 18)
        .visible(() -> depositTarget.get() != DepositTarget.EnderChest && refillEmpties.get())
        .build()
    );

    private final Setting<Integer> maxDepositDistance = sgDeposit.add(new IntSetting.Builder()
        .name("最大存放距离")
        .description("禁止机器人走向超过此方块数（直线距离）的箱子。如果所有标记的箱子都超过该距离，机器人会选择原地挂起，而不是跋山涉水穿越整张地图——螺旋挖矿会不断将工作面推离基地，所以这是限制往返路程的安全阀。0 = 无限制。")
        .defaultValue(1024)
        .min(0).max(10000).sliderRange(0, 4000)
        .visible(() -> depositTarget.get() != DepositTarget.EnderChest)
        .build()
    );

    private final Setting<Boolean> renderChests = sgDeposit.add(new BoolSetting.Builder()
        .name("渲染箱子")
        .description("在每个标记的存放箱和补给箱位置绘制一个方框。")
        .defaultValue(true)
        .visible(() -> depositTarget.get() != DepositTarget.EnderChest)
        .build()
    );

    private final Setting<ToolType> toolType = sgTools.add(new EnumSetting.Builder<ToolType>()
        .name("补充工具类型")
        .description("当手头工具耐久告急时，从末影箱拿取哪种工具。Auto（自动）会根据你要挖的方块机智推导（沙子/沙砾 → 铲子，深层石/石头 → 镐，原木 → 斧头）。")
        .defaultValue(ToolType.Auto)
        .build()
    );

    private final Setting<Boolean> alsoRestockShovel = sgTools.add(new BoolSetting.Builder()
        .name("附带补充铲子")
        .description("除了主工具外，手里常备一把全新的铲子。这样在采石场遇到沙砾/沙子时，会使用趁手的铲子瞬间挖掉，而不是用镐子痛苦煎熬。在存储循环期间只要末影箱开启就会顺手补货——只需在末影箱里散放几把备用铲子即可。尽力而为机制：即使没有铲子也绝不会暂停运行（与主工具不同）。关闭，或主工具本就是铲子时，此项不作为。")
        .defaultValue(true)
        .build()
    );

    private final Setting<Integer> restockDurability = sgTools.add(new IntSetting.Builder()
        .name("最小工具耐久度")
        .description("当工具剩余耐久低于此数值时，立即从末影箱换一把新的。")
        .defaultValue(60)
        .min(1).sliderRange(1, 200)
        .build()
    );

    private final Setting<Boolean> reserveSilk = sgTools.add(new BoolSetting.Builder()
        .name("保留精准采集")
        .description("绝不提取带有精准采集的工具，将你的精准采集镐死死留给末影箱（让 Meteor 的 AutoTool 的 'silk-touch-for-ender-chest' 去用它）。如果你使用时运或普通附魔挖矿请保持开启；如果你正真切地用精准采集下矿，请务必关闭。")
        .defaultValue(true)
        .build()
    );

    private final Setting<Boolean> restockFromShulker = sgTools.add(new BoolSetting.Builder()
        .name("从潜影盒补充工具")
        .description("当背包里没有新工具时，从存放于末影箱内的“工具专用潜影盒”里掏一把出来：放置末影箱 → 拿出工具盒 → 放置并打开 → 抓取新工具 → 敲掉工具盒放回（带着剩下的工具） → 收回末影箱。这让末影箱区区一格就能塞满一整盒备用工具，专为极限长时间挂机打造。工具盒通过其内部物品（装着全新“补充工具”）自动识别，无需特殊命名或染色，绝不碰你的战利品盒子。关闭 = 仅在存储循环时抓取散装工具（这要求你在末影箱里散放备用工具）。")
        .defaultValue(false)
        .build()
    );

    private final Setting<Boolean> stopToolFight = sgTools.add(new BoolSetting.Builder()
        .name("叫停工具拔河")
        .description("将工具选择权让渡给 Meteor 的 AutoTool，彻底终结快捷栏的“工具拔河”。当 Baritone 和 Meteor 同时运行自动工具时，它们会为快捷栏大打出手（每秒切换约 30 次），这将打断所有的方块破坏动作，使整个区块冻结。开启后：如果你启用了 Meteor 的 AutoTool，插件会在启动时直接禁用 Baritone 的自动工具，防患于未然；作为后手，如果在运行中检测到槽位疯狂跳动，也会强制介入禁用。关闭模块时恢复。如果你不用 Meteor AutoTool 则一切照旧。无论如何，Meteor 的 AutoTool 在选工具上都更胜一筹。")
        .defaultValue(true)
        .build()
    );

    private final Setting<Boolean> pauseOnHazard = sgSafety.add(new BoolSetting.Builder()
        .name("遇险暂停")
        .description("若身旁惊现岩浆，或有非友好玩家逼近，立刻悬崖勒马暂停作业。")
        .defaultValue(true)
        .build()
    );

    private final Setting<Double> hazardPlayerRange = sgSafety.add(new DoubleSetting.Builder()
        .name("玩家靠近暂停范围")
        .description("如果有其他玩家进入此方块距离以内，立刻暂停。")
        .defaultValue(48)
        .min(0).sliderRange(0, 128)
        .visible(pauseOnHazard::get)
        .build()
    );

    private final Setting<Boolean> pauseToEat = sgSafety.add(new BoolSetting.Builder()
        .name("暂停以进食")
        .description("饥饿度低下时暂停挖矿，以便 AutoEat（或你本人）能安心把饭吃完。Baritone 采石场会强制鼠标按住镐子进行挖掘，这会打断咀嚼动作——没了这个设置，机器人就会在吃和挖之间无限死循环，直到饿死。暂停期间释放采石场控制权；吃饱喝足后继续开干。如果你身上没吃的，此项不生效（毕竟暂停了你也变不出食物）。")
        .defaultValue(true)
        .build()
    );

    private final Setting<Integer> eatBelowHunger = sgSafety.add(new IntSetting.Builder()
        .name("饥饿度低于此值进食")
        .description("当饥饿度降至该点数或更低时暂停（20 = 满）。将此值设置在等于或高于你 AutoEat 的触发阈值，这样一旦 AutoEat 想开吃，采石场就能立刻让步（如果我们设得低，在缝隙期依然会死循环）。满血复活（20）后继续挖矿。")
        .defaultValue(18)
        .min(1).max(19).sliderRange(1, 19)
        .visible(pauseToEat::get)
        .build()
    );

    private final Setting<Boolean> restockFood = sgSafety.add(new BoolSetting.Builder()
        .name("从潜影盒补充食物")
        .description("弹尽粮绝时，撬开末影箱里的“食物专用潜影盒”饱餐一顿——这是一套独立于战利品和工具补充的独立循环。放末影箱 → 取食物盒 → 放置并打开 → 抓取食物（优先级：金胡萝卜 → 附魔金苹果 → 金苹果 → 熟肉/面包 → 其他可食用物） → 敲掉放回 → 收回末影箱。只要手头优质食物降至“最小保留食物量”以下就立刻触发（1 = 吃掉最后一口时），触发条件纯看食物库存，而非饥饿度，确保你在饿肚子前就备好新粮。同样通过内容物识别，绝不碰战利品盒子。所有动作带有与主程序一致的重试验证机制，不怕卡顿丢失盒子。尽力而为机制：如果没找到食物盒，发个警告继续挖，绝不原地罢工。请在末影箱里备好一整盒食物。关闭 = 饿死事小，靠出门带的干粮死撑。")
        .defaultValue(false)
        .build()
    );

    private final Setting<Integer> minFoodOnHand = sgSafety.add(new IntSetting.Builder()
        .name("最小保留食物量")
        .description("当背包中优质（无风险）食物数量低于此值时，立刻呼叫空投（补充食物）。1（默认）= 吃掉最后一份食物的瞬间进行补充。更高的值能为你保留更大的生命缓冲。触发条件完全基于食物数量，因此补充会在饥饿暂停生效之前未雨绸缪地发生。")
        .defaultValue(1)
        .min(1).max(64).sliderRange(1, 32)
        .visible(restockFood::get)
        .build()
    );

    private final Setting<Integer> foodRestockCount = sgSafety.add(new IntSetting.Builder()
        .name("食物补充数量")
        .description("每次补给从食物盒里掏出多少物资——机器人会补足到这么多个优质食物（按优先级提取整组）。64 = 满满一组（例如金胡萝卜），足以支撑漫长的岁月。强制向上取值至少等于“最小保留食物量”，决不会出现补完还低于触发线这种蠢事。")
        .defaultValue(64)
        .min(1).max(1024).sliderRange(16, 256)
        .visible(restockFood::get)
        .build()
    );

    private final Setting<Integer> pauseRetryTicks = sgSafety.add(new IntSetting.Builder()
        .name("暂停重试刻数")
        .description("在因遇险或缺少资源而暂停后，等待多久再次探头检查是否安全。")
        .defaultValue(40)
        .min(5).sliderRange(5, 200)
        .build()
    );

    private final Setting<Boolean> debugLog = sgSafety.add(new BoolSetting.Builder()
        .name("调试日志")
        .description("将机器人的行为轨迹（状态变更、区块推进及剩余目标计数、存储步骤、暂停、推给 Baritone 的参数）带时间戳地记录在游戏的 latest.log 中，前缀为 '(Foreman)'。日常挂机请关闭；测试捉虫时可开启以截取可分享的日志，查完关掉。日志会在同一文件里与 Baritone 的寻路数据交相辉映。")
        .defaultValue(false)
        .build()
    );

    // ----- 洞穴处理 -----
    // 深板岩层深度的洞穴会让清理区域内布满气腔/洞窟。clearArea 会跳过空气（没东西可挖），
    // 但 Baritone 保守的下落默认值会使它拒绝跳到洞窟周围的实心方块上，于是永远绕路或者干脆放弃
    // （随后我们的 30 秒停滞跳过机制会把还有剩余方块的区块整个抛弃）。只要有好装备加不死图腾，
    // 就可以安全地放宽这些限制。这些参数仅在模块激活时推送给原版 Baritone，并在停用时恢复原值，
    // 因此绝不会泄漏到你手动使用 Baritone 的场合。岩浆绝对禁止踏入/跳入（岩浆落点始终保持
    // 无限高成本，且强制关闭 'assume-walk-on-lava'），而重力方块（沙子/沙砾）连锁塌落的规避
    // 则保留 Baritone 的安全默认值。

    private final Setting<Boolean> caveHandling = sgCave.add(new BoolSetting.Builder()
        .name("洞穴处理")
        .description("解开 Baritone 的移动枷锁，让它敢于纵身跳入洞穴去开采周遭的方块，而不是面对虚空绕路甚至直接抛弃该区块。仅在模块激活时注入，关闭后乖乖恢复。深板岩层千疮百孔，建议常开；若想信奉 Baritone 那套绝对安全的移动哲学，请关闭。")
        .defaultValue(true)
        .build()
    );

    private final Setting<Integer> maxFallHeight = sgCave.add(new IntSetting.Builder()
        .name("最大坠落高度")
        .description("Baritone 在没有水桶的情况下，愿意纵身跃上坚实地面的最大落差（即 Baritone 的 'maxFallHeightNoWater'，原版默认值为 3，意为无伤极限）。拉高能让机器人大胆跳下矿洞深井。它绝不会往岩浆里跳（岩浆落点成本无限高）。20 ≈ 有好甲在身就能扛下的落差；255 = 信仰之跃（纯靠不死图腾硬扛）。")
        .defaultValue(20)
        .min(3).max(255).sliderRange(3, 64)
        .visible(caveHandling::get)
        .build()
    );

    private final Setting<Boolean> allowParkourPlace = sgCave.add(new BoolSetting.Builder()
        .name("允许跑酷垫方块")
        .description("允许 Baritone 在半空中凌空垫置方块以制造跑酷落脚点。极其可靠；能有效横跨洞穴岩架间的小裂谷。平衡模式下常开。")
        .defaultValue(true)
        .visible(caveHandling::get)
        .build()
    );

    private final Setting<Boolean> allowDiagonalDescend = sgCave.add(new BoolSetting.Builder()
        .name("允许对角线下降")
        .description("允许 Baritone 呈对角线向下踩步。略带风险（可能蹭到未经安全检查的相连方块），但能显著加快下矿洞的速度。平衡模式下常开。")
        .defaultValue(true)
        .visible(caveHandling::get)
        .build()
    );

    private final Setting<Boolean> allowParkour = sgCave.add(new BoolSetting.Builder()
        .name("允许跑酷")
        .description("允许 Baritone 助跑起跳越过裂谷。不如垫方块可靠，且容易跳过头，因此默认打入冷宫——如果你追求极具侵略性的洞穴狂飙，请开启。")
        .defaultValue(false)
        .visible(caveHandling::get)
        .build()
    );

    private final Setting<Boolean> allowDiagonalAscend = sgCave.add(new BoolSetting.Builder()
        .name("允许对角线上升")
        .description("允许 Baritone 呈对角线向上跨步攀爬。平衡模式下默认关闭；如果你追求极具侵略性的寻路，请将其开启。")
        .defaultValue(false)
        .visible(caveHandling::get)
        .build()
    );

    // ----- 渲染 -----

    private final Setting<Boolean> renderArea = sgRender.add(new BoolSetting.Builder()
        .name("渲染选区")
        .description("在世界中绘制出有限挖掘区域的边界框（同时，在“手动选对角”模式下，会高亮显示你准星瞄准的方块以及正在拉扯生成的选区预览框）。仅在开启“限制区域”时生效。")
        .defaultValue(true)
        .visible(limitArea::get)
        .build()
    );

    private final Setting<ShapeMode> shapeMode = sgRender.add(new EnumSetting.Builder<ShapeMode>()
        .name("渲染样式")
        .description("选区框在游戏内的显示方式：实心面填充（Sides）、纯线条描边（Lines），或是双管齐下（Both）。")
        .defaultValue(ShapeMode.Both)
        .visible(() -> limitArea.get() && renderArea.get())
        .build()
    );

    private final Setting<SettingColor> sideColor = sgRender.add(new ColorSetting.Builder()
        .name("表面填充颜色")
        .description("选区框各个侧面的实心填充颜色。")
        .defaultValue(new SettingColor(0, 200, 255, 30))
        .visible(() -> limitArea.get() && renderArea.get())
        .build()
    );

    private final Setting<SettingColor> lineColor = sgRender.add(new ColorSetting.Builder()
        .name("轮廓线条颜色")
        .description("选区框边缘轮廓线的颜色。")
        .defaultValue(new SettingColor(0, 200, 255, 255))
        .visible(() -> limitArea.get() && renderArea.get())
        .build()
    );

    // ---------------- State ----------------

    private enum State {
        SELECT,            // 手动选对角模式：等待玩家标记两个角落
        MINING,            // Baritone 正在挖掘目标方块
        COLLECT,           // 吸尘清扫：在前往下一个子区域前，走过去捡起刚清空区域的掉落物
        UNSTICK,           // 手动破坏辅助：对 Baritone 卡住的方块按住挖掘，然后恢复
        CLEAR_AREA,        // 挖出一小块空间，让末影箱和潜影盒都有地方放
        PLACE_ECHEST,      // 放置末影箱（多步骤）
        ECHEST_TAKE,       // 打开末影箱、补充镐子、取出一个空潜影盒（多步骤）
        PLACE_SHULKER,     // 放置空潜影盒（多步骤）
        SHULKER_FILL,      // 打开潜影盒，每刻倒入一组目标物品（多步骤）
        BREAK_SHULKER,     // 敲掉装满的潜影盒以拾取它
        PICKUP_SHULKER,    // 在重新打开末影箱之前，追上并捡起敲掉的满载潜影盒
        ECHEST_STORE,      // 重新打开末影箱，每刻存入一组装满的潜影盒（多步骤）
        BREAK_ECHEST,      // 敲掉末影箱以收回它
        RESTOCK,           // 工具潜影盒补充循环（由内嵌 RestockPhase 状态机驱动）
        FOOD_RESTOCK,      // 食物潜影盒补充循环（由内嵌 FoodPhase 状态机驱动）
        DEPOSIT,           // 前往标记的箱子、卸下满载潜影盒、补货空盒（DepositPhase 状态机）
        PAUSED,            // 遇险 / 等待中
        DONE               // 末影箱已装满满载的潜影盒
    }

    /**
     * 放置序列中单个子步骤的结果。
     */
    private enum Place {BUSY, DONE, FAILED}

    /**
     * 工具潜影盒补充循环（{@link State#RESTOCK} 状态）的各子相位。从存放于末影箱内的工具潜影盒中
     * 取出一把新工具，然后把潜影盒放回去：放置末影箱 → 打开 →
     * 取出工具盒 → 关闭 → 放置潜影盒 → 打开 → 取出工具 → 关闭 → 敲掉潜影盒 → 重新打开
     * 末影箱 → 放回潜影盒 → 关闭 → 敲掉末影箱 → 完成。
     */
    private enum RestockPhase {
        PLACE_ECHEST,   // 放置末影箱
        OPEN_ECHEST,    // 打开它
        TAKE_SHULKER,   // 把工具潜影盒拉进快捷栏
        CLOSE_ECHEST,   // 关闭箱子
        PLACE_SHULKER,  // 放置工具潜影盒
        OPEN_SHULKER,   // 打开它
        TAKE_TOOL,      // 把一把新工具抓进快捷栏
        STOW_TOOL,      // 把磨损（未损坏）的工具放回潜影盒
        CLOSE_SHULKER,  // 关闭它
        BREAK_SHULKER,  // 敲掉工具潜影盒（掉落时带着剩余 + 存回的工具）
        PICKUP_SHULKER, // 等待掉落的工具潜影盒被收集
        REOPEN_ECHEST,  // 重新打开末影箱
        RETURN_SHULKER, // 把工具潜影盒放回箱子
        CLOSE_ECHEST2,  // 关闭箱子
        BREAK_ECHEST,   // 敲掉并收回末影箱
        DONE            // 继续挖矿（若循环中止则转入暂停）
    }

    /**
     * 食物潜影盒补充循环（{@link State#FOOD_RESTOCK} 状态）的各子相位。与工具潜影盒循环如出一辙：
     * 撬开存放于末影箱内的食物潜影盒，按优先级顺序取出食物，放回潜影盒，收回末影箱。
     * 放置末影箱 → 打开 → 取出食物盒 → 关闭 → 放置
     * 潜影盒 → 打开 → 取出食物 → 关闭 → 敲掉潜影盒 → 重新打开末影箱 → 放回潜影盒 → 关闭 → 敲掉
     * 末影箱 → 完成。每个世界/容器动作都是在独立刻上发出的单个数据包 + 动作延迟，
     * 且破坏/拾取使用共享的“沉降 → 追赶 → 确认”跟踪器，与工具循环完全一致。
     */
    private enum FoodPhase {
        PLACE_ECHEST,   // 放置末影箱
        OPEN_ECHEST,    // 打开它
        TAKE_SHULKER,   // 把食物潜影盒拉进快捷栏
        CLOSE_ECHEST,   // 关闭箱子
        PLACE_SHULKER,  // 放置食物潜影盒
        OPEN_SHULKER,   // 打开它
        TAKE_FOOD,      // 按优先级顺序抓取食物，直到补足数量
        CLOSE_SHULKER,  // 关闭它
        BREAK_SHULKER,  // 敲掉食物潜影盒（掉落时带着剩余的食物）
        PICKUP_SHULKER, // 等待掉落的食物潜影盒被收集
        REOPEN_ECHEST,  // 重新打开末影箱
        RETURN_SHULKER, // 把食物潜影盒放回箱子
        CLOSE_ECHEST2,  // 关闭箱子
        BREAK_ECHEST,   // 敲掉并收回末影箱
        DONE            // 继续挖矿
    }

    /**
     * 补充循环要提取哪种工具。Auto（自动）= 根据目标方块的可挖掘标签推导。
     */
    public enum ToolType {Auto, Pickaxe, Shovel, Axe, Hoe}

    /**
     * 当 {@code limit-area} 开启时，有限挖矿区域的定义方式。
     */
    public enum AreaMode {ChunksFromStart, CornerSelect}

    /**
     * ChunksFromStart 选区框相对于激活时所在区块的位置。
     */
    public enum AreaAnchor {Center, Corner}

    /**
     * 满载潜影盒的最终归宿。参见 {@code deposit-target}。
     */
    public enum DepositTarget {EnderChest, DepositChests, EnderChestThenChests}

    /**
     * 一次存放行程的各子相位（{@link State#DEPOSIT} 状态）。满载的潜影盒存放在
     * 末影箱（野外缓冲区）里，并且一直待在那里，直到机器人站在存放箱前——因此
     * 在返回基地途中死亡也绝不会让整批物资滞留荒野（它们在全球共享的末影箱里，
     * 而不是机器人的背包中）。流程：以干净的背包走向最近的存放箱 → 到达箱子后，
     * 从末影箱中取出满载的战利品盒（放置末影箱 → 打开 → 拉出 → 敲掉）→ 把它们倾倒进
     * 存放箱 → （若开启补充）走向最近的、独立的补给箱，只取末影箱装得下数量的空盒 →
     * 把这些空盒直接存入末影箱 → 回去继续挖矿。
     */
    private enum DepositPhase {
        PATH_TO_DEPOSIT,                                             // 走向存放箱（背包干净；满盒安全地留在末影箱里）
        PULL_PLACE, PULL_OPEN, PULL_FILLED, PULL_CLOSE, PULL_BREAK,  // 在箱子处：从末影箱中取出满载的战利品盒
        OPEN_DEPOSIT, DEPOSIT_FILLED, CLOSE_DEPOSIT,                 // 把它们倾倒进存放箱
        PATH_TO_SUPPLY, OPEN_SUPPLY, TAKE_EMPTIES, CLOSE_SUPPLY,     // 补货空盒（只取末影箱装得下的数量）
        STOCK_PLACE, STOCK_OPEN, STOCK_EMPTIES, STOCK_CLOSE, STOCK_BREAK, // 把这些空盒存入末影箱
        DONE
    }

    private State state = State.MINING;
    private int step = 0;                   // 当前状态内的子步骤
    private int attempts = 0;               // 子步骤内的重试/超时计数器
    private int timer = 0;                  // 动作之间的倒计时
    private BlockPos placedEchest = null;   // 本循环放置末影箱的位置
    private BlockPos placedShulker = null;  // 本循环放置潜影盒的位置
    private BlockPos pendingPlace = null;   // 放置过程中选定的位置（子步骤之间）
    private String placeFail = "";          // 上一次 tickPlace 返回 FAILED 的原因（用于暂停消息）
    private final java.util.Set<BlockPos> placeTried = new java.util.HashSet<>(); // 本次尝试中放置数据包失败过的位置
    private String doneReason = "存储空间已满"; // 进入 DONE 状态的原因（用于消息/动作）
    private IBaritone baritone;
    private final java.util.Random random = new java.util.Random();
    // 本次运行中我们修改过的 Baritone 设置 -> 原始值，停用时恢复。
    private final java.util.Map<String, Object> savedBaritone = new java.util.HashMap<>();

    // 工具冲突自动修复（见“叫停工具拔河”）：两个工具选择器（Baritone 自动工具 vs Meteor
    // AutoTool）可能每刻都在翻转快捷栏选中槽位，取消每一次破坏。我们在每个挖矿刻采样
    // 选中的槽位；如果它在 1 秒窗口内变化太多次即为拔河，此时只推送一次
    // Baritone autotool=false（停用时恢复），让单一选择器掌权。
    private int selSlotPrev = -1;
    private int toolSwitchCount = 0;
    private int toolWindowTicks = 0;
    private boolean baritoneAutoToolSuppressed = false;
    private static final int TOOL_FIGHT_SWITCHES = 10;  // 窗口内选中槽位变化达到此次数 = 判定为冲突
    private static final int TOOL_FIGHT_WINDOW = 20;     // 1 秒采样窗口
    private static final Direction[] HORIZONTAL = {Direction.NORTH, Direction.EAST, Direction.SOUTH, Direction.WEST};

    // 向外的区块螺旋（区块坐标）。startC* 是激活时捕获的螺旋中心；
    // 螺旋步进器从它向外推进，curC* 是当前正在清理的区块。
    private int startCX, startCZ, curCX, curCZ;
    private int spX, spZ, spDir, spSegLen, spSegLeft, spSegDone; // 向外正方形螺旋步进器
    private int quarryTopY = 0; // 采石场顶棚（玩家起始 Y + 1）；clearArea 方框的顶部

    // ClearArea 引擎状态（原版 BuilderProcess 采石场）。
    private boolean clearAreaStarted = false; // 是否已为当前区块发布 clearArea 指令
    private int clearAreaStallTicks = 0;      // builder 活跃期间机器人未移动的刻数
    private BlockPos lastClearPos = null;     // 上一次玩家位置，用于停滞检测
    private static final int CLEARAREA_STALL_TICKS = 20 * 10; // 挖矿时 10 秒未移动 = 卡住 -> 跳过该区域
    private static final int TRAVEL_STALL_TICKS = 20 * 30;    // 前往基地箱子途中 30 秒未移动 = 放弃
    private boolean wantToEat = false;        // 饥饿暂停滞回：食物降至进食阈值时锁存，吃饱后清除

    // 触及范围下限：我们会推送给 Baritone 的最低 blockReachDistance。低于此值时，
    // 客户端十字准星射线检测总是差一点命中较薄/偏移的方块（栅栏/墙），
    // 于是挖掘每刻重新 START 而不是持续到完成，区块随之停滞
    // （在一份 2b 数据包日志中捕获：连续 10 次 START_DESTROY_BLOCK，从未 STOP）。
    // mining-reach 设置自身的最小值与此一致。
    private static final float MIN_MINING_REACH = 2.7f;

    // 手动破坏辅助（State.UNSTICK）：当 Baritone 在挖掘中卡在一个无法完成破坏的方块上时
    // （上文那种栅栏/边缘方块的 START 刷屏），插件接管并对该问题方块自己按住一次挖掘
    // ——显式旋转 + 连续 updateBlockBreakingProgress，与潜影盒/末影箱的破坏完全一致——
    // 这不受降低后的客户端十字准星触及范围约束（原版交互距离约 4.5）。成功后把子区域交还给
    // Baritone；只有当这也无法推进时才回退到原来的 10 秒跳过机制。这是保证恢复的一半
    // （触及范围下限是“预防为主”的一半）。
    private static final int UNSTICK_STALL_TICKS = 20 * 3;    // 挖矿时 3 秒未移动 -> 尝试辅助（远早于 10 秒跳过）
    private static final int UNSTICK_BREAK_TICKS = 20 * 6;    // 每个方块最多按住破坏 6 秒，超时放弃该方块
    private static final int UNSTICK_MAX_BLOCKS = 8;         // 机器人未移动时的连续辅助破坏上限，之后跳过子区域
    private static final double UNSTICK_REACH = 4.5;       // 原版交互距离——独立于被调低的 Baritone 十字准星触及范围
    private BlockPos unstickPos = null;       // 辅助当前正在按住破坏的方块
    private int unstickTicks = 0;             // 在当前卡住方块上已花费的破坏刻数
    private int unstickBlocksDone = 0;        // 机器人上次移动以来的辅助破坏数（跳过前的上限）
    private int subBoxRetries = 0;            // 当前子区域因验证为未清空而重跑的次数（上限 = 清理重试次数）

    // Drop-collection (State.COLLECT): after a sub-box clears, walk over its dropped kept-items.
    private int[] collectBounds = null;       // {x1,z1,x2,z2} of the sub-box being vacuumed (snapshot)
    private boolean collectStalled = false;   // 把子区域的“卡住”标志传递到 afterSubBox
    private ItemEntity collectTarget = null;  // 当前正走向的掉落物
    private boolean collectPathed = false;    // 是否已对 collectTarget 发布寻路（false = 仍在等它沉降）
    private int collectSettleTicks = 0;       // 为当前掉落物沉降到地面已等待的刻数
    private int collectTargetTicks = 0;       // 走向当前掉落物已花费的刻数（单件放弃看门）
    private int collectTotalTicks = 0;        // 本子区域整个吸尘清扫已花费的刻数（总上限）
    private final java.util.Set<Integer> collectSkip = new java.util.HashSet<>(); // 已放弃够取的掉落物
    private static final int COLLECT_ITEM_TICKS = 20 * 3;   // 3 秒内没走到一个掉落物就跳过它
    private static final int COLLECT_SETTLE_TICKS = 20;     // 追赶新掉落物前最多等 1 秒让它沉降

    // 子区域细分（方案 B）：把每个区块按 clear-box-size 划分为单元格清理，机器人因此在单元格之间
    // 换位，走回自己的掉落物上方（并捡起它们）。subBoxes 保存当前正在挖的区块的 {x1,z1,x2,z2}
    // 单元格；subBoxIdx 是当前正在清理的那一个。
    private final List<int[]> subBoxes = new java.util.ArrayList<>();
    private int subBoxIdx = 0;

    // 有界区域（激活时解析，或在角落标记完成后解析）。所有方块坐标均为闭区间。
    // 当 areaLimited 为 false 时螺旋无限延伸，这些字段不使用（旧版行为）。
    private boolean areaLimited = false;
    private int areaMinX, areaMaxX, areaMinZ, areaMaxZ, areaMinY, areaMaxY;
    private int gridCxMin, gridCxMax, gridCzMin, gridCzMax; // 覆盖方框的区块网格
    private int areaChunksTotal, areaChunksDone;            // 进度（按水平层）+ 层完成检测
    private int curLayerTopY = 0;                           // 有界区域：当前正在横扫的层的顶部 Y（自上而下递减）
    private boolean areaComplete = false;                   // 下至 areaMinY 的每一层都已清空/跳过
    // CornerSelect：通过选区按键标记的两个角落（本次运行设置前为 null）。
    private BlockPos corner1 = null, corner2 = null;

    // 工具潜影盒补充循环（State.RESTOCK）。'restocking' 把共享的 CLEAR_AREA 口袋准备流程
    // 导入补充状态机而不是存储循环；'restockPhase' 是当前子相位；
    // 若设置了 'restockAbort'，循环会在收回末影箱后带着该消息暂停，
    // 而不是恢复挖矿。
    private boolean restocking = false;
    private RestockPhase restockPhase = RestockPhase.PLACE_ECHEST;
    private String restockAbort = null;
    private boolean restockTookFresh = false; // TAKE_TOOL 是否拿到了新工具（因此可以存回磨损的）？
    private int restockShulkersBefore = 0;    // 放置的那个被收回前，背包中含工具的潜影盒数量
    private int restockReturnedBefore = -1;   // RETURN_SHULKER：存入前末影箱中的工具潜影盒数（确认它落位）
    private int echestStoredBefore = -1;      // ECHEST_STORE：存入前末影箱中的满载潜影盒数（确认它落位）

    // 食物潜影盒补充循环（State.FOOD_RESTOCK）。'foodRestocking' 把共享的 CLEAR_AREA
    // 口袋准备流程导入食物状态机；'foodPhase' 是当前子相位。它是尽力而为机制：如果找不到
    // 食物盒（或没有可食用的食物），循环仍会收回末影箱、发出警告，并锁存
    // 'foodRestockExhausted' 以免反复撬动末影箱重试——挖矿照常继续（食物不足与工具损坏不同，
    // 绝不会让运行停滞；锁存在重新激活时清除）。'foodTookAny' 记录是否真的取出了食物，
    // 'foodShulkerEmptied' 表示潜影盒里的食物已被掏空（这样变空的盒子在拾取/放回时仍可识别），
    // 'foodReturnedBefore' 确认放回存储成功落位。
    private boolean foodRestocking = false;
    private FoodPhase foodPhase = FoodPhase.PLACE_ECHEST;
    private String foodRestockAbort = null;
    private boolean foodTookAny = false;
    private boolean foodShulkerEmptied = false;
    private boolean foodRestockExhausted = false;
    private int foodReturnedBefore = -1;

    // Shared shulker-drop pickup (used by the loot-storage cycle AND the tool-restock cycle): after
    // breaking a placed shulker, walk onto its drop and confirm it's back in the inventory before moving
    // on. A broken shulker can bounce a block off the break spot, so we chase the actual ItemEntity —
    // let it settle, then re-path onto it as it drifts — instead of standing on a stale break spot.
    private ItemEntity pickupDrop = null;     // 我们正走向的掉落潜影盒物品实体
    private boolean pickupPathed = false;     // 是否已发布寻路（false = 仍在沉降）
    private int pickupSettleTicks = 0;        // 为掉落物沉降到地面已等待的刻数
    private BlockPos pickupGoal = null;       // 上次寻路到的方块（掉落物漂移时重新寻路）
    private int pickupAttempts = 0;           // 总等待刻数（放弃上限）
    private int pickupBefore = 0;             // 敲掉前背包中匹配的潜影盒数（成功 = 数量上升）
    private boolean pickupSnapshotTaken = false; // 破坏进行中：破坏前的计数已快照
    private int pickupBreakTicks = 0;         // 对该方块挥击已花费的刻数（幽灵方块破坏上限）

    // Deposit-chest trip (State.DEPOSIT). 'depositActive' = the bot uses fixed deposit/supply chests at a
    // base (any deposit-target other than EnderChest). The ender chest stays the FIELD buffer (filled
    // shulkers are stored into it and empties taken from it, exactly like the EnderChest cycle); a trip
    // only happens once the echest runs out of empties, and the trip extracts the filled shulkers back
    // out of the echest to haul them. 'depositPhase' is the trip sub-phase; 'depositChest' the chest
    // currently in use; 'triedChests' the ones skipped this trip (full/unreachable); the travel fields
    // detect a stuck walk-out. 'echestExhausted' marks that the echest has no empty shulkers left.
    private boolean depositActive = false;
    private boolean echestExhausted = false;
    private DepositPhase depositPhase = DepositPhase.PATH_TO_DEPOSIT;
    private BlockPos depositChest = null;
    private final List<BlockPos> triedChests = new java.util.ArrayList<>();
    private int depositTravelTicks = 0;
    private BlockPos lastTravelPos = null;
    private boolean finishAfterDeposit = false; // 有界区域的最终卸货：本次行程结束后停止
    private boolean tripExtracted = false;      // 本次行程已把满载潜影盒从末影箱中取出
    private boolean tripRefilled = false;       // 本次行程至少补了一个空潜影盒回末影箱
    private int echestFreeAfterExtract = 0;     // 取出后末影箱的空闲槽位数 = 可补货的空盒数量

    public MassExtractor() {
        super(CATEGORY_MIKU_BUILD, "挖空置域采矿", "挂机批量挖矿工具。空置域化挖掘、掉落物全收集、挖掘沙砾和沙子时不会被卡住、自动存储物资，装入末影箱内的潜影盒中，自动修复/更换工具");
    }

    // ---------------- 生命周期 ----------------

    @Override
    public void onActivate() {
        dbg("=== 激活 === 目标方块=%d 保留物品=%d 最低Y=%d 动作延迟=%d 填充延迟=%d 限制区域=%b",
            mineBlocks.get().size(), keepItems.get().size(), minYLevel.get(), actionDelay.get(), fillDelay.get(), limitArea.get());
        baritone = BaritoneAPI.getProvider().getPrimaryBaritone();
        applyBaritoneSettings();
        timer = 0;
        placedEchest = null;
        placedShulker = null;
        pendingPlace = null;
        corner1 = null;
        corner2 = null;
        areaComplete = false;
        restocking = false;
        restockPhase = RestockPhase.PLACE_ECHEST;
        restockAbort = null;
        foodRestocking = false;
        foodPhase = FoodPhase.PLACE_ECHEST;
        foodRestockAbort = null;
        foodTookAny = false;
        foodShulkerEmptied = false;
        foodRestockExhausted = false;
        foodReturnedBefore = -1;
        selSlotPrev = -1;
        toolSwitchCount = 0;
        toolWindowTicks = 0;
        baritoneAutoToolSuppressed = false;
        // 在 Meteor AutoTool 正在运行时主动把工具选择权让给它，让 Baritone-vs-Meteor 的
        // 快捷栏拔河根本没有机会开始（省去约 1 秒的检测窗口）。detectToolFight() 作为后手兜底，
        // 应对激活之后才开启 AutoTool 的情况。（在 applyBaritoneSettings 和上面的重置之后推送，
        // 因此不会被覆盖；由 pushBaritone 做快照，停用时恢复 Baritone 的自动工具。）
        if (stopToolFight.get() && meteorAutoToolActive()) {
            pushBaritone(BaritoneAPI.getSettings(), "autotool", false);
            baritoneAutoToolSuppressed = true;
            dbg("工具冲突：激活时检测到 Meteor AutoTool 正在运行 -> 主动将 Baritone 的 autotool 设为 false");
        }
        depositActive = (depositTarget.get() != DepositTarget.EnderChest);
        echestExhausted = false;
        depositPhase = DepositPhase.PATH_TO_DEPOSIT;
        depositChest = null;
        triedChests.clear();
        lastTravelPos = null;
        depositTravelTicks = 0;
        finishAfterDeposit = false;
        tripExtracted = false;
        echestFreeAfterExtract = 0;
        ScanData.clear();   // 忘记上一次运行的扫描结果；新扫描在区域解析后运行一次

        // CornerSelect 模式：先别挖——停在 SELECT 状态，等玩家标记两个角落
        // （由 selectCorners() 处理，它会解析方框并开始挖矿）。资源扫描在那里、
        // 方框确定之后才运行。
        if (limitArea.get() && areaMode.get() == AreaMode.CornerSelect) {
            areaLimited = true;
            go(State.SELECT);
            info("请标出挖矿区域：瞄准一个方块并按下选区按键标记第 1 个角，然后再按一次标记第 2 个角。");
            return;
        }

        resolveArea();   // 无界螺旋，或以激活区块为中心的 ChunksFromStart 方框
        seedSpiral();
        runChunkScan();  // 对挖矿区域的一次性资源扫描（在边界解析之后）
        go(State.MINING);
        startMining();
    }

    @Override
    public void onDeactivate() {
        dbg("=== 停用 ===");
        stopMining();
        restoreBaritone();   // 把我们推送过的所有 Baritone 设置恢复为用户的原始值
        corner1 = null;
        corner2 = null;
    }

    // ---------------- CornerSelect：Excavator 式双角标记 ----------------

//    @EventHandler
//    private void onMouseButton(MouseButtonEvent event) {
//        if (event.action == KeyAction.Press) {
//            tryMarkCorner();
//            tryMarkChests();
//        }
//    }

    @EventHandler
    private void onKey(KeyEvent event) {
        if (event.action == KeyAction.Press) {
            tryMarkCorner();
            tryMarkChests();
        }
    }

    /**
     * 处理两个标记按键：把准星瞄准的箱子加入存放箱或补给箱列表。
     */
    private void tryMarkChests() {
        if (mc.currentScreen != null || depositTarget.get() == DepositTarget.EnderChest) return;
        if (markDepositBind.get().isPressed()) markChest(depositChests, "deposit");
        if (refillEmpties.get() && markSupplyBind.get().isPressed()) markChest(supplyChests, "supply");
    }

    /**
     * 把准星下方的方块加入给定的箱子坐标列表（忽略重复）。
     */
    private void markChest(Setting<List<String>> list, String kind) {
        if (!(mc.crosshairTarget instanceof BlockHitResult bhr)) return;
        BlockPos pos = bhr.getBlockPos();
        String key = pos.getX() + " " + pos.getY() + " " + pos.getZ();
        var updated = new java.util.ArrayList<>(list.get());
        if (updated.contains(key)) {
            info("该 %s箱（%d, %d, %d）已经被标记过了。", kind, pos.getX(), pos.getY(), pos.getZ());
            return;
        }
        updated.add(key);
        list.set(updated);
        info("已标记%s箱 %d, %d, %d（共 %d 个）。", kind, pos.getX(), pos.getY(), pos.getZ(), updated.size());
    }

    /**
     * 把箱子坐标列表（"x y z" 字符串）解析为 BlockPos，跳过格式错误的条目。
     */
    private List<BlockPos> parseChests(List<String> raw) {
        List<BlockPos> out = new java.util.ArrayList<>();
        for (String s : raw) {
            String[] p = s.trim().split("\\s+");
            if (p.length != 3) continue;
            try {
                out.add(new BlockPos(Integer.parseInt(p[0]), Integer.parseInt(p[1]), Integer.parseInt(p[2])));
            } catch (NumberFormatException ignored) {
            }
        }
        return out;
    }

    private List<BlockPos> depositChestList() {
        return parseChests(depositChests.get());
    }

    private List<BlockPos> supplyChestList() {
        return parseChests(supplyChests.get());
    }

    /**
     * 在 {@code chests} 中找出本次行程尚未尝试过的最近箱子，且不超过最大存放距离（或返回 null）。
     */
    private BlockPos nearestChest(List<BlockPos> chests) {
        BlockPos feet = mc.player.getBlockPos();
        BlockPos best = null;
        double bestD = Double.MAX_VALUE;
        for (BlockPos c : chests) {
            if (triedChests.contains(c)) continue;
            double d = feet.getSquaredDistance(c);
            if (d < bestD) {
                bestD = d;
                best = c;
            }
        }
        if (best != null && maxDepositDistance.get() > 0) {
            double max = maxDepositDistance.get();
            if (bestD > max * max) return null; // 所有未尝试的箱子都超出范围
        }
        return best;
    }

    /**
     * SELECT 状态下，按下选区按键会把准星下的方块标记为下一个角落。
     * 第一次按下设定第 1 角，第二次设定第 2 角并开始挖掘已解析的方框。
     */
    private void tryMarkCorner() {
        if (state != State.SELECT || mc.currentScreen != null) return;
        if (!selectionBind.get().isPressed()) return;
        if (!(mc.crosshairTarget instanceof BlockHitResult bhr)) return;
        BlockPos pos = bhr.getBlockPos();
        if (corner1 == null) {
            corner1 = pos;
            info("第 1 个角已设定：%d, %d, %d。请瞄准对角方块再按一次。", pos.getX(), pos.getY(), pos.getZ());
        } else {
            corner2 = pos;
            info("第 2 个角已设定：%d, %d, %d —— 开始挖掘该区域。", pos.getX(), pos.getY(), pos.getZ());
            resolveAreaFromCorners();
            seedSpiral();
            runChunkScan();  // 对刚标记区域的一次性资源扫描
            go(State.MINING);
            startMining();
        }
    }

    // ---------------- 选区方框渲染 ----------------

    @EventHandler
    private void onRender3D(Render3DEvent event) {
        // 存放箱与补给箱的渲染独立于挖矿区域方框。
        if (renderChests.get() && depositTarget.get() != DepositTarget.EnderChest) {
            for (BlockPos c : depositChestList())
                event.renderer.box(c, sideColor.get(), lineColor.get(), shapeMode.get(), 0);
            if (refillEmpties.get())
                for (BlockPos c : supplyChestList())
                    event.renderer.box(c, sideColor.get(), lineColor.get(), shapeMode.get(), 0);
        }
        if (!limitArea.get() || !renderArea.get()) return;
        if (state == State.SELECT) {
            // 描出准星下方的方块，以及第 1 角和拉扯中的选区框（设置后）
            if (mc.crosshairTarget instanceof BlockHitResult bhr) {
                BlockPos aim = bhr.getBlockPos();
                event.renderer.box(aim, sideColor.get(), lineColor.get(), shapeMode.get(), 0);
                if (corner1 != null) renderBounds(event, corner1, aim);
            }
            if (corner1 != null) event.renderer.box(corner1, sideColor.get(), lineColor.get(), shapeMode.get(), 0);
        } else if (areaLimited) {
            // 已解析的挖矿方框（方块坐标是闭区间 -> 在最大侧 +1 以覆盖方块）
            event.renderer.box(areaMinX, areaMinY, areaMinZ, areaMaxX + 1, areaMaxY + 1, areaMaxZ + 1,
                sideColor.get(), lineColor.get(), shapeMode.get(), 0);
        }
    }

    /**
     * 渲染一个横跨两个闭区间方块角的方框（覆盖完整的方块）。
     */
    private void renderBounds(Render3DEvent event, BlockPos a, BlockPos b) {
        event.renderer.box(
            Math.min(a.getX(), b.getX()), Math.min(a.getY(), b.getY()), Math.min(a.getZ(), b.getZ()),
            Math.max(a.getX(), b.getX()) + 1, Math.max(a.getY(), b.getY()) + 1, Math.max(a.getZ(), b.getZ()) + 1,
            sideColor.get(), lineColor.get(), shapeMode.get(), 0);
    }

    /**
     * 切换到新状态，重置当前状态的子步骤与重试计数器。
     */
    private void go(State s) {
        if (s != state) dbg("状态 %s -> %s", state, s);
        state = s;
        step = 0;
        attempts = 0;
    }

    /**
     * 单个动作后的等待：{@code action-delay} 加上一个随机的 0..抖动百分比额外值。
     * 结果总是 &ge; action-delay，所以抖动绝不会让机器人变快（无脱机风险）；
     * 它只是打破完美的定时规律性。
     */
    private int nextDelay() {
        return withJitter(actionDelay.get());
    }

    /**
     * 容器内槽位转移（潜影盒装填 / 末影箱存放）的更快节奏。
     */
    private int fillMoveDelay() {
        return withJitter(fillDelay.get());
    }

    private int withJitter(int base) {
        int pct = delayJitter.get();
        if (pct <= 0) return base;
        int maxExtra = Math.round(base * (pct / 100f));
        return maxExtra > 0 ? base + random.nextInt(maxExtra + 1) : base;
    }

    /**
     * 仅在“调试日志”开启时输出调试跟踪到 latest.log。
     */
    private void dbg(String fmt, Object... args) {
        if (debugLog.get()) LOG.info(args.length == 0 ? fmt : String.format(fmt, args));
    }

    /**
     * 统计采石场 Y 区间内一个区块方框中还剩多少目标方块、其中多少暴露于空气——用于诊断。
     * 让日志能区分区块是被过早推进（仍有可达目标）还是真正清空了。为控制成本设有上限。
     */
    private int[] countMineBlocksInChunk(int cx, int cz) {
        int bx = cx << 4, bz = cz << 4;
        int x1 = bx, x2 = bx + 15, z1 = bz, z2 = bz + 15;
        int floor = areaMinY, ceil = areaMaxY;
        if (areaLimited) {
            x1 = Math.max(x1, areaMinX);
            x2 = Math.min(x2, areaMaxX);
            z1 = Math.max(z1, areaMinZ);
            z2 = Math.min(z2, areaMaxZ);
        }
        int total = 0, exposed = 0;
        List<Block> blocks = mineBlocks.get();
        for (int y = ceil; y >= floor && total < 4096; y--) {
            for (int x = x1; x <= x2; x++) {
                for (int z = z1; z <= z2; z++) {
                    BlockPos p = new BlockPos(x, y, z);
                    if (blocks.contains(mc.world.getBlockState(p).getBlock())) {
                        total++;
                        if (isExposed(p)) exposed++;
                    }
                }
            }
        }
        return new int[]{total, exposed};
    }

    private boolean isExposed(BlockPos p) {
        for (Direction d : Direction.values()) {
            var st = mc.world.getBlockState(p.offset(d));
            if (st.isAir() || st.isReplaceable()) return true;
        }
        return false;
    }

    /**
     * 安全暂停：停下、警告，并在延迟后重新检查（防停滞保证）。
     */
    private void pause(String msg) {
        dbg("暂停（来自 %s 状态）：%s", state, msg);
        warning(msg);
        stopMining();
        state = State.PAUSED;
        step = 0;
        attempts = 0;
        timer = pauseRetryTicks.get();
    }

    /**
     * 按名称推送 ClearArea 采石场所需的少量原版 Baritone 设置（全部按名称操作，
     * 因此插件与 Baritone jar 的映射保持解耦）。采石场本身由传给 {@code clearArea} 的方框驱动，
     * 所以没有需要配置的区域/扫描设置。
     */
    private void applyBaritoneSettings() {
        Settings s = BaritoneAPI.getSettings();
        savedBaritone.clear();                       // 为本次运行建立全新快照
        pushBaritone(s, "allowbreak", true);
        // 站得离每个方块更近（更低触及范围），让方块掉落时机器人处于约 1 格拾取范围内 ->
        // 由机器人收集产出，而不是任其消失。Baritone 原版为 4.5。
        // 把推送的触及范围钳制到可用下限：低于约 2.7 时十字准星射线检测总是错过较薄/
        // 偏移的方块（栅栏/墙），Baritone 会每刻重发 START_DESTROY_BLOCK 而不是
        // 把一次挖掘持续到完成，区块随之停滞。设置项自身最小值为 2.7；此处防范过时的配置。
        pushBaritone(s, "blockreachdistance", Math.max(MIN_MINING_REACH, miningReach.get().floatValue()));
        // 限制 Baritone 寻找找不到的路径的时长，让 builder 无法够到的基岩包裹/岩浆阻挡的
        // 方块快速失败，而不是按默认值冻结 2 秒/5 秒。采石场目标总是很近，
        // 可达路径远在 1 秒内就能找到。
        pushBaritone(s, "failuretimeoutms", 1000L);
        pushBaritone(s, "planaheadfailuretimeoutms", 1000L);

        // 始终自上而下挖。原版 clearArea 是最近优先，会先挖到方框底部再向上推进。
        // buildInLayers 每次 清理一层 Y；layerOrder=true 使顺序为从上到下
        // （BuilderProcess: "if (layerOrder.value) { // top to bottom"）。breakFromAbove 让机器人
        // 站在层上直接破坏正下方的方块（触及循环从 dy=-1 开始），这正是逐层下降得以实现的关键。
        // 全部在停用时恢复。
        pushBaritone(s, "buildinlayers", true);
        pushBaritone(s, "layerorder", true);   // true = 从上到下
        // Baritone 自身的层厚度。有界运行每次已经只交给 clearArea 一个区域切片（layer-height 高），
        // 因此把整个切片做成单个 Baritone 层：在一个层内 builder 会前往最近的
        // 可破坏方块，所以（配合 breakFromAbove 站在顶部）它会先自上而下清掉最近的
        // 一整柱方块，再走向下一列——而不是以平坦的单格通道横扫切片
        // （layerHeight=1 会把 2 格高的切片拆成两次水平横扫）。
        // 无界螺旋保持单格层，使其全高区块方框仍严格一次降一级、自上而下。
        // 无界螺旋使用 2 格层：一次自上而下降两级，减少横扫次数。
        pushBaritone(s, "layerheight", limitArea.get() ? layerThickness() : 2);
        pushBaritone(s, "breakfromabove", true);

        // 直接破坏沙砾/沙子而不是在上面空转。原版 Baritone 的 avoidUpdatingFallingBlocks 默认为 TRUE：
        // 它“绝不破坏紧邻无支撑重力方块的方块”（避免沙子/沙砾连锁塌落）。在采石场里，
        // 沙砾区内的每个方块都紧邻无支撑的沙砾，于是 builder 拒绝下手并在候选方块间永久摇摆，
        // 从未完成任何破坏（即报告过的“沙砾上卡住来回切换”问题）。我们就是要清掉它，
        // 所以关掉这个保护。pauseMiningForFallingBlocks（保持 TRUE）让机器人保持耐心：
        // 先破坏沙砾，等塌落沉降后再继续——不空转。两者都在停用时恢复。
        pushBaritone(s, "avoidupdatingfallingblocks", false);
        pushBaritone(s, "pauseminingforfallingblocks", true);

        // 洞穴处理：放宽下落/跳跃限制，让机器人跳进洞窟去够到方块。无论如何岩浆都绝不会被
        // 踏入/跳入（那些移动保持无限成本），并且强制 assume-walk-on-lava 关闭，
        // 防止杂散配置让机器人踩着岩浆走路。
        if (caveHandling.get()) {
            pushBaritone(s, "maxfallheightnowater", maxFallHeight.get());
            pushBaritone(s, "allowparkour", allowParkour.get());
            pushBaritone(s, "allowparkourplace", allowParkourPlace.get());
            pushBaritone(s, "allowdiagonaldescend", allowDiagonalDescend.get());
            pushBaritone(s, "allowdiagonalascend", allowDiagonalAscend.get());
            pushBaritone(s, "assumewalkonlava", false);
            dbg("已推送洞穴设置：最大坠落=%d 跑酷=%b 跑酷垫方块=%b 对角下降=%b 对角上升=%b",
                maxFallHeight.get(), allowParkour.get(), allowParkourPlace.get(), allowDiagonalDescend.get(), allowDiagonalAscend.get());
        }
        dbg("已推送 Baritone（原版）设置：allowbreak=true 自上而下=true(buildInLayers+layerOrder+breakFromAbove) 分层高度=%d(%s) 破坏沙砾=true(avoidUpdatingFallingBlocks=false,pauseForSettle=true) 失败超时=1000ms 洞穴处理=%b 底层Y=%d",
            limitArea.get() ? layerThickness() : 2, limitArea.get() ? "每片先挖柱" : "逐格横扫（无限模式）", caveHandling.get(), minYLevel.get());
    }

    /**
     * 按小写名称设置一个 Baritone 设置项，并在本次运行首次触碰它时快照当前值，
     * 以便 {@link #restoreBaritone()} 能在停用时放回原值（我们的推送不会泄漏到用户的手动
     * Baritone 使用中）。按名称驱动，因此插件与 Baritone 的映射保持解耦。
     */
    @SuppressWarnings({"unchecked", "rawtypes"})
    private void pushBaritone(Settings s, String lowerName, Object value) {
        Settings.Setting setting = s.byLowerName.get(lowerName);
        if (setting == null) {
            warning("未找到名为 '%s' 的 Baritone 设置项。", lowerName);
            return;
        }
        if (!savedBaritone.containsKey(lowerName)) savedBaritone.put(lowerName, setting.value);
        setting.value = value;
    }

    /**
     * 把本次运行修改过的每个 Baritone 设置恢复为其快照的原始值。
     */
    @SuppressWarnings({"unchecked", "rawtypes"})
    private void restoreBaritone() {
        if (savedBaritone.isEmpty()) return;
        Settings s = BaritoneAPI.getSettings();
        for (var e : savedBaritone.entrySet()) {
            Settings.Setting setting = s.byLowerName.get(e.getKey());
            if (setting != null) setting.value = e.getValue();
        }
        dbg("已将 %d 项 Baritone 设置恢复为原始值", savedBaritone.size());
        savedBaritone.clear();
    }

    // ---------------- 主循环 ----------------

    @EventHandler
    private void onTick(TickEvent.Pre event) {
        if (mc.player == null || mc.world == null) return;

        // 让路给物品使用（进食/饮水）：咬一口的过程中暂停插件自身的动作，
        // 这样我们绝不会在一口吃到一半时重启挖掘。这涵盖插件的存储/存放破坏——
        // 但不涵盖 Baritone 采石场，它在自己的处理器上运行并持续强制攻击点击；
        // 下面的饥饿暂停会释放采石场，让这口饭能吃完。
        if (mc.player.isUsingItem()) return;

        // CornerSelect：在两个角落都标记完成前保持空闲（由输入事件 + 渲染处理），
        // 并且不要让危险检查在选区过程中暂停我们。
        if (state == State.SELECT) return;

        if (timer > 0) {
            timer--;
            return;
        }

        // 因危险（任何状态）或饥饿（仅在 MINING 状态——采石场才是与 AutoEat 争抢的那位；
        // 在存储/存放中途暂停会把已放置的箱子晾在那里）而暂停。
        boolean hazard = pauseOnHazard.get() && isHazard();
        boolean hungry = hungerPauseActive() && (state == State.MINING || state == State.PAUSED);
        if (hazard || hungry) {
            if (state != State.PAUSED) {
                warning(hazard ? "检测到危险 - 暂停。" : "饥饿较低 — 暂停，等待 AutoEat 进食。");
                stopMining();
                state = State.PAUSED;
                step = 0;
            }
            timer = pauseRetryTicks.get();
            return;
        }

        switch (state) {
            case MINING -> tickMining();
            case COLLECT -> tickCollect();
            case UNSTICK -> tickUnstick();
            case CLEAR_AREA -> tickClearArea();
            case PLACE_ECHEST -> tickPlaceEchest();
            case ECHEST_TAKE -> tickEchestTake();
            case PLACE_SHULKER -> tickPlaceShulker();
            case SHULKER_FILL -> tickShulkerFill();
            case BREAK_SHULKER -> tickBreakShulker();
            case PICKUP_SHULKER -> tickPickupShulker();
            case ECHEST_STORE -> tickEchestStore();
            case BREAK_ECHEST -> tickBreakEchest();
            case RESTOCK -> tickRestock();
            case FOOD_RESTOCK -> tickFoodRestock();
            case DEPOSIT -> tickDeposit();
            case PAUSED -> tickPaused();
            case DONE -> finishStorage();
        }
    }

    // ----- MINING -----

    /**
     * 如果 Meteor 的 AutoTool 模块已启用——那么一旦 Baritone 的自动工具关闭，它就是唯一的工具选择器。
     */
    private boolean meteorAutoToolActive() {
        try {
            return meteordevelopment.meteorclient.systems.modules.Modules.get()
                .isActive(meteordevelopment.meteorclient.systems.modules.player.AutoTool.class);
        } catch (Throwable t) {
            dbg("meteorAutoToolActive 检查失败：%s", t.toString());
            return false;
        }
    }

    /**
     * 自动修复快捷栏工具拔河（见“叫停工具拔河”）。每个挖矿刻采样：如果选中的
     * 快捷栏槽位每秒变化很多次，两个工具选择器（Baritone 自动工具与 Meteor 的 AutoTool）在争抢，
     * 每次破坏都被取消。此时我们禁用 Baritone 的自动工具（按名称推送，快照原始值，
     * 停用时恢复），让单一选择器保持控制权。锁存——一旦本次运行已抑制，停止检查。
     * 插件本身在 MINING 期间绝不改变选中的槽位，
     * 所以此处的抖动一定是外部造成的。
     */
    private void detectToolFight() {
        if (!stopToolFight.get() || baritoneAutoToolSuppressed) return;
        int sel = Via.getSelectedSlot();
        if (selSlotPrev != -1 && sel != selSlotPrev) toolSwitchCount++;
        selSlotPrev = sel;
        if (++toolWindowTicks >= TOOL_FIGHT_WINDOW) {
            if (toolSwitchCount >= TOOL_FIGHT_SWITCHES) {
                pushBaritone(BaritoneAPI.getSettings(), "autotool", false);
                baritoneAutoToolSuppressed = true;
                warning("检测到工具拔河（快捷栏槽位每秒切换 %d 次）——已禁用 Baritone 的自动选工具，让破坏动作得以维持（Meteor 的 AutoTool 仍会继续选择）。", toolSwitchCount);
                dbg("工具冲突：%d 刻内选中槽位切换了 %d 次 -> 已将 Baritone 的 autotool 设为 false", TOOL_FIGHT_WINDOW, toolSwitchCount);
            }
            toolSwitchCount = 0;
            toolWindowTicks = 0;
        }
    }

    private void tickMining() {
        detectToolFight();   // 自动修复导致破坏冻结的快捷栏工具拔河（见“叫停工具拔河”）
        // 每个动作延迟周期丢弃一件垃圾物品，防止丢弃爆发多个数据包。
        if (dropJunk.get() && dropOneJunk()) {
            timer = nextDelay();
            return;
        }

        // 让目标方块远离快捷栏（BepHax 式快捷栏清理）。原版拾取机制会
        // 先填满空的快捷栏槽位再填主背包，导致挖掘到的方块堆满快捷栏，
        // 没有槽位来暂存潜影盒/末影箱——这就是"潜影盒被取出但从未放置"的根源。
        // 每个动作延迟周期将一组目标物品从快捷栏移回主背包（一个数据包，不会爆发）。
        if (sweepHotbarTargets()) {
            timer = nextDelay();
            return;
        }

        // 真正的"满"触发：仅当空的主背包槽位耗尽时触发（快捷栏除外——
        // 它被清空目标物品并预留作暂存）。计算空位而非占用量，意味着预留物品
        // （末影箱、备用工具、食物）永远不会提前触发，部分目标堆叠持续填充
        // （原版会先合并到已有堆叠再消耗空位），直到背包真的装满才存储。
        boolean normalFull = requireFullStacks.get()
            ? !canHoldMoreTarget()                              // 每组目标都堆叠至 64，无空位
            : emptyMainSlots() <= freeSlotsBeforeStore.get();   // 旧版模式：空位余量
        // 溢出保护（方案 A）：开启要求满堆叠时，循环等待每组都达到 64。
        // 但当某种目标远比另一种常见时（例如碎深板岩 vs 凝灰岩），常见的那种
        // 会将主背包填满至 0 空位，而稀有种留下不足 64 的部分堆叠——
        // 因此 canHoldMoreTarget() 始终为 true，机器人永远在空转。新的丰富掉落物
        // 随后溢出到快捷栏，而上面的 sweepHotbarTargets() 无法重新定位它们（主背包已满），
        // 一旦快捷栏也满了，它们就会在地上消失——损失惨重。检测到这个确切状态
        // （主背包已满 + 目标物品滞留在快捷栏）后立即存储，不再等待未满组的堆叠。
        // 填充也会从快捷栏拉取（findPlayerSlotInContainer 扫描全部 36 个槽位），
        // 因此溢出会被存储，而不是被丢弃。
        boolean overflowStranded = emptyMainSlots() == 0 && hotbarHasTarget();
        boolean invFull = normalFull || overflowStranded;
        if (invFull && hasTargetStacks()) {                      // never start a cycle with nothing to store
            stopMining();
            if (!normalFull && overflowStranded)
                info("背包已塞满且目标物品溢出到快捷栏——立即存储，而不是继续绕圈补满最后一组零散堆叠。");
            dbg("背包已满（%s%s）——开始存储循环",
                requireFullStacks.get() ? "所有堆叠已满 64" : "主背包空位<=" + freeSlotsBeforeStore.get(),
                overflowStranded ? " / 溢出保护" : "");
            if (countItem(Items.ENDER_CHEST) == 0) {
                pause("背包里没有末影箱。");
                return;
            }
            restocking = false;                                  // CLEAR_AREA routes to the storage cycle
            go(State.CLEAR_AREA);
            return;
        }

        // Tool-shulker restock: no fresh tool of the chosen type left anywhere, and an ender chest on
        // hand to crack open the tool-shulker. Reuses CLEAR_AREA for pocket prep, then runs the RESTOCK
        // FSM (which leaves the haul untouched — it only swaps a fresh tool in).
        if (restockFromShulker.get() && toolNeedsRestock() && countItem(Items.ENDER_CHEST) > 0) {
            stopMining();
            dbg("没有完好的工具了——开始工具潜影盒补充循环");
            restocking = true;                                   // CLEAR_AREA routes to the restock FSM
            restockAbort = null;
            restockPhase = RestockPhase.PLACE_ECHEST;
            go(State.CLEAR_AREA);
            return;
        }

        // Food-shulker restock: out of food (good food on hand below the threshold) and an ender chest in
        // hand to crack the food-shulker. Its own cycle, independent of the loot/tool cycles — fires on food
        // COUNT, not hunger, so a fresh stack is staged before the hunger pause ever triggers. Best-effort:
        // a missing/empty food-shulker warns + latches rather than stalling the run.
        if (restockFood.get() && !foodRestockExhausted
            && countGoodFood() < minFoodOnHand.get()
            && countItem(Items.ENDER_CHEST) > 0) {
            stopMining();
            dbg("食物不足（现有 %d 个优质食物）——开始食物潜影盒补充循环", countGoodFood());
            foodRestocking = true;                               // CLEAR_AREA routes to the food FSM
            restocking = false;
            foodRestockAbort = null;
            foodTookAny = false;
            foodShulkerEmptied = false;
            foodPhase = FoodPhase.PLACE_ECHEST;
            go(State.CLEAR_AREA);
            return;
        }

        // Mining is the stock-Baritone ClearArea quarry: clear the current chunk box, then spiral.
        tickClearAreaMining();
    }

    // ----- CLEAR_AREA: open a pocket so the echest + shulker both have somewhere to go -----

    private void tickClearArea() {
        // Tidy the hotbar: shift a target block the hotbar picked up during mining back into the main
        // inventory when there's room. (Staging the echest/shulker no longer needs a *free* hotbar slot —
        // tickPlace swaps into the hotbar if it's full — so this is just housekeeping, never a blocker.)
        if (sweepHotbarTargets()) {
            timer = nextDelay();
            return;
        }

        BlockPos feet = mc.player.getBlockPos();
        // Break the four horizontal neighbours at feet + head height, leaving the floor
        // (feet.down()) intact. Breaks continuously (every tick) like normal mining, and
        // only touches solid non-bedrock blocks — an already-open area is a no-op.
        for (Direction dir : HORIZONTAL) {
            for (int dy = 0; dy <= 1; dy++) {
                BlockPos p = feet.offset(dir).up(dy);
                if (p.getY() < minYLevel.get()) continue;
                var st = mc.world.getBlockState(p);
                if (!st.isReplaceable() && st.getBlock() != Blocks.BEDROCK) {
                    BlockUtils.breakBlock(p, true);
                    return; // continuous; resume next tick (no action-delay during breaking)
                }
            }
        }
        go(foodRestocking ? State.FOOD_RESTOCK : restocking ? State.RESTOCK : State.PLACE_ECHEST); // pocket cleared
        timer = nextDelay();
    }

    // ----- PLACE_ECHEST (select -> place -> swapBack, one packet per tick) -----

    private void tickPlaceEchest() {
        switch (tickPlace(s -> s.getItem() == Items.ENDER_CHEST)) {
            case DONE -> {
                placedEchest = pendingPlace;
                dbg("已放置末影箱于 %s", placedEchest.toShortString());
                go(State.ECHEST_TAKE);
                timer = nextDelay();
            }
            case FAILED -> pause("无法放置末影箱 —— " + placeFail + "。");
            case BUSY -> {
            }
        }
    }

    // ----- ECHEST_TAKE: open, restock pickaxe, stock carried empties, pull one empty shulker -----

    private void tickEchestTake() {
        switch (step) {
            case 0 -> {
                openBlock(placedEchest);
                step = 1;
                timer = nextDelay();
            }
            case 1 -> {
                if (isContainerOpen()) {
                    step = 2;
                    attempts = 0;
                    timer = nextDelay();
                } else if (++attempts >= 20) pause("末影箱未能打开。");
                else timer = nextDelay();
            }
            case 2 -> { // restock pickaxe if low (at most one shift-move)
                if (!isContainerOpen()) {
                    pause("末影箱意外关闭。");
                    return;
                }
                restockTool(mc.player.currentScreenHandler);
                step = depositActive ? 3 : 4; // deposit mode: stock empties from a refill back into the echest first
                timer = nextDelay();
            }
            case 3 -> { // STOCK: push any carried empty shulkers INTO the echest (echest = the field supply)
                if (!isContainerOpen()) {
                    pause("末影箱意外关闭。");
                    return;
                }
                ScreenHandler h = mc.player.currentScreenHandler;
                int playerSlot = findPlayerSlotInContainer(h, this::isEmptyShulkerStack);
                if (playerSlot >= 0 && containerHasRoomFor(h, h.slots.get(playerSlot).getStack())) {
                    quickMove(h, playerSlot);       // one carried empty into the echest, then loop
                    timer = fillMoveDelay();
                    return;
                }
                step = 4;
                timer = nextDelay();      // nothing more to stock (or echest full)
            }
            case 4 -> { // pull one empty shulker straight into the HOTBAR (so it can be placed), or finish
                if (!isContainerOpen()) {
                    pause("末影箱意外关闭。");
                    return;
                }
                ScreenHandler h = mc.player.currentScreenHandler;
                int shulkerSlot = findContainerSlot(h, this::isEmptyShulker);
                if (shulkerSlot >= 0) {
                    int free = freeHotbarSlot();
                    if (free != -1) swapToHotbar(h, shulkerSlot, free); // one packet, lands in hotbar
                    else
                        quickMove(h, shulkerSlot);                     // fallback: at least pull it out (PLACE_SHULKER then stages it)
                    dbg("已将空潜影盒移入快捷栏槽位 %d", free);
                    step = 5;
                } else if (countShulkers(this::isEmptyShulkerInInv) > 0) {
                    dbg("末影箱空了但身上还有备用空盒——直接使用"); // echest was full, couldn't stock it
                    step = 5; // skip the pull; PLACE_SHULKER finds the carried empty
                } else {
                    dbg("末影箱里已经没有空潜影盒了");
                    step = 6;
                }
                timer = nextDelay();
            }
            case 5 -> {
                closeScreen();
                go(State.PLACE_SHULKER);
                timer = nextDelay();
            }
            default -> { // 6: no empty shulkers anywhere
                closeScreen();
                if (depositActive) {
                    // Out of empties with a full load of haul in hand: the proactive trip (detected in
                    // tickEchestStore, when the inventory was clear) should normally fire first, so this
                    // is the cold-start fallback (no empties were ever loaded). Can't pack the haul.
                    pause("空潜影盒已用尽——末影箱和背包里都没有了。"
                        + "请装入空潜影盒（或在补给箱中备货），然后重新开关一次本模块。");
                } else if (countShulkers(this::isFilledShulkerInInv) > 0)
                    go(State.BREAK_SHULKER); // store what we have first
                else if (countShulkers(this::isEmptyShulkerInInv) > 0)
                    go(State.PLACE_SHULKER); // use an inventory spare
                else {
                    doneReason = "末影箱里的空潜影盒已用尽";
                    go(State.DONE);
                }
                timer = nextDelay();
            }
        }
    }

    // ----- PLACE_SHULKER -----

    private void tickPlaceShulker() {
        switch (tickPlace(this::isEmptyShulkerStack)) {
            case DONE -> {
                placedShulker = pendingPlace;
                dbg("已放置潜影盒于 %s", placedShulker.toShortString());
                go(State.SHULKER_FILL);
                timer = nextDelay();
            }
            case FAILED -> pause("无法放置潜影盒 —— " + placeFail + "。");
            case BUSY -> {
            }
        }
    }

    // ----- SHULKER_FILL: open, then shift one target stack per tick -----

    private void tickShulkerFill() {
        switch (step) {
            case 0 -> {
                openBlock(placedShulker);
                step = 1;
                timer = nextDelay();
            }
            case 1 -> {
                if (isContainerOpen()) {
                    step = 2;
                    attempts = 0;
                    timer = nextDelay();
                } else if (++attempts >= 20) pause("潜影盒未能打开。");
                else timer = nextDelay();
            }
            case 2 -> { // move ONE target stack into the shulker per tick (only target ever moves)
                if (!isContainerOpen()) {
                    pause("潜影盒意外关闭。");
                    return;
                }
                ScreenHandler h = mc.player.currentScreenHandler;
                int playerSlot = findPlayerSlotInContainer(h, itemStack -> isTargetStack(itemStack) && !keepInventoryItems.get().contains(itemStack.getItem()));
                if (playerSlot < 0) {
                    step = 3;
                    timer = nextDelay();
                    return;
                }
                // no target left → sealed
                // Destination-aware: only shift if the shulker can actually take this stack. If it's
                // full, stop here — the post-store loop will place a fresh shulker and keep going.
                if (!containerHasRoomFor(h, h.slots.get(playerSlot).getStack())) {
                    step = 3;
                    timer = nextDelay();
                    return;
                }
                quickMove(h, playerSlot);     // QUICK_MOVE moves only the clicked (target) stack
                timer = fillMoveDelay();       // faster cadence for in-container transfers
            }
            default -> {
                closeScreen();
                go(State.BREAK_SHULKER);
                timer = nextDelay();
            } // 3
        }
    }

    // ----- BREAK_SHULKER -----

    private void tickBreakShulker() {
        if (placedShulker != null
            && mc.world.getBlockState(placedShulker).getBlock() instanceof ShulkerBoxBlock) {
            if (!pickupSnapshotTaken) {
                beginPickup(this::isFilledShulkerInInv);
                pickupSnapshotTaken = true;
            } // snapshot once, before it pops
            BlockUtils.breakBlock(placedShulker, true); // continuous until it pops (drops filled)
            return; // breaking must run every tick to make progress — no action-delay here
        }
        if (pickupSnapshotTaken) {
            // We actually broke a placed shulker — chase + collect the drop before reopening the echest. A
            // broken shulker can bounce a block off the break spot and 2b's pickup physics won't grab it
            // from a stationary stand, so the bot walks onto it (else ECHEST_STORE finds nothing and the
            // filled shulker is left behind). The filled shulker always goes back into the ender chest (the
            // field buffer); it never sits in the working inventory during mining.
            pickupSnapshotTaken = false;
            go(State.PICKUP_SHULKER);
        } else {
            // Nothing was placed/broken this visit — we already hold filled shulker(s) — just store them.
            placedShulker = null;
            go(State.ECHEST_STORE);
        }
        timer = nextDelay();
    }

    // ----- PICKUP_SHULKER: walk onto the broken filled shulker before reopening the echest -----

    private void tickPickupShulker() {
        switch (tickPickupDrop(placedShulker, this::isFilledShulkerInInv)) {
            case BUSY -> {
            }
            case GAVE_UP -> {
                dbg("拾取：放弃追逐装满的潜影盒——存储手上的物品");
                placedShulker = null;
                go(State.ECHEST_STORE);
            }
            case DONE -> {
                placedShulker = null;
                go(State.ECHEST_STORE);
            }
        }
        timer = nextDelay();
    }

    // ----- ECHEST_STORE: reopen echest, push filled shulker(s) in one per tick -----

    private void tickEchestStore() {
        switch (step) {
            case 0 -> {
                openBlock(placedEchest);
                echestStoredBefore = -1;
                step = 1;
                timer = nextDelay();
            }
            case 1 -> {
                if (isContainerOpen()) {
                    step = 2;
                    attempts = 0;
                    timer = nextDelay();
                } else if (++attempts >= 20) pause("末影箱未能重新打开。");
                else timer = nextDelay();
            }
            case 2 -> { // one filled shulker into the echest per tick
                if (!isContainerOpen()) {
                    pause("末影箱意外关闭。");
                    return;
                }
                ScreenHandler h = mc.player.currentScreenHandler;
                // Confirm the previous shift-click actually landed in the chest before issuing the next or
                // finishing — otherwise a rejected last move would close the chest with the shulker still in
                // hand (carried, not stored).
                if (echestStoredBefore >= 0) {
                    if (countContainerMatches(h, this::isFilledShulkerStack) > echestStoredBefore) {
                        echestStoredBefore = -1;
                        attempts = 0;   // confirmed stored — look for the next one
                    } else if (++attempts > 20 * 3) {
                        dbg("存储：装满的潜影盒 3 秒后仍未确认入库——重试"); // re-issue below
                        echestStoredBefore = -1;
                        attempts = 0;
                    } else {
                        timer = nextDelay();
                        return;
                    }
                }
                int playerSlot = findPlayerSlotInContainer(h, this::isFilledShulkerStack);
                if (playerSlot < 0) {
                    step = 3;
                    timer = nextDelay();
                    return;
                } // nothing left to store
                if (!containerHasRoomFor(h, h.slots.get(playerSlot).getStack())) { // echest full of shulkers
                    if (depositActive) {
                        // Full of filled shulkers IS the trip trigger. Recover the echest with a clean
                        // inventory, then resumeMining() starts the deposit trip (so we never keep mining
                        // and pack the inventory with blocks before there's room to pull the shulkers out).
                        echestExhausted = true;
                        info("末影箱已被装满的潜影盒塞满——出发前往存放箱卸货。");
                        closeScreen();
                        go(State.BREAK_ECHEST);
                        timer = nextDelay();
                        return;
                    }
                    closeScreen();
                    doneReason = "末影箱已被装满的潜影盒塞满";
                    go(State.DONE);
                    timer = nextDelay();
                    return;
                }
                echestStoredBefore = countContainerMatches(h, this::isFilledShulkerStack); // confirm it lands next tick
                quickMove(h, playerSlot);
                timer = fillMoveDelay();
            }
            default -> { // 3: done storing — detect echest exhaustion, then loop another shulker or recover
                ScreenHandler h = mc.player.currentScreenHandler;
                // Deposit mode: with the inventory now clear, if the echest holds no empty shulker (and we
                // aren't carrying one), it's exhausted — resumeMining() will start a deposit trip from this
                // clean state (so the EXTRACT leg has room to pull the filled shulkers back out).
                if (depositActive && isContainerOpen()
                    && findContainerSlot(h, this::isEmptyShulker) == -1
                    && countShulkers(this::isEmptyShulkerInInv) == 0) {
                    echestExhausted = true;
                    info("用掉了最后一个空潜影盒——末影箱已满；出发前往存放箱卸货。");
                }
                closeScreen();
                if (!echestExhausted && countShulkers(this::isEmptyShulkerInInv) > 0 && hasTargetStacks())
                    go(State.PLACE_SHULKER);
                else go(State.BREAK_ECHEST);
                timer = nextDelay();
            }
        }
    }

    // ----- BREAK_ECHEST -----

    private void tickBreakEchest() {
        if (!breakAndCollectEchest()) return; // break + chase the ender chest drop before resuming
        resumeMining();
        timer = nextDelay();
    }

    private void resumeMining() {
        if (areaComplete) {                 // bounded area finished (this was the final storage cycle)
            // Deposit mode: deliver the last shulkers (stored in the echest) before stopping — the trip's
            // EXTRACT leg pulls them out; if the echest holds none it falls straight through to DONE.
            if (depositActive && !depositChestList().isEmpty()) {
                dbg("区域完成 -> 最后一次存放行程");
                finishAfterDeposit = true;
                beginDepositTrip();
                return;
            }
            dbg("最后一次存储后区域完成 -> DONE");
            doneReason = "自定义区域已完全清空";
            go(State.DONE);
            return;
        }
        // Deposit-chest mode: the ender chest has run out of empty shulkers (it's full of filled ones) ->
        // make a trip to haul the filled shulkers out to a deposit chest and refill empties.
        if (depositActive && echestExhausted) {
            echestExhausted = false;
            beginDepositTrip();
            return;
        }
        dbg("在区块 [%d,%d] 继续挖掘", curCX, curCZ);
        go(State.MINING);
        startMining();
    }

    /**
     * Storage is exhausted: stop the module, and (if 'auto-disconnect' is on) leave the server too.
     */
    private void finishStorage() {
        boolean disconnect = autoDisconnect.get();
        dbg("DONE（%s）-> %s", doneReason, disconnect ? "断开连接并关闭模块" : "关闭模块");
        info("存储完成：%s。%s", doneReason, disconnect ? " 正在断开连接。" : "");
        if (disconnect) disconnectFromServer("MassExtractor 挖矿模块：" + doneReason);
        toggle();
    }

    /**
     * Cleanly leave the current server with a reason shown on the disconnect screen.
     */
    private void disconnectFromServer(String reason) {
        if (mc.getNetworkHandler() != null) {
            mc.getNetworkHandler().getConnection().disconnect(Text.literal(reason));
        }
    }

    // ----- PAUSED -----

    private void tickPaused() {
        boolean hazard = pauseOnHazard.get() && isHazard();
        boolean hungry = hungerPauseActive();
        if (!hazard && !hungry) {
            info("威胁已解除——继续挖掘。");
            resumeMining();
        } else {
            timer = pauseRetryTicks.get();
        }
    }

    // ---------------- Deposit-chest trips (optional) ----------------
    // The ender chest is the FIELD buffer: during mining, filled shulkers are stored into it and empties
    // taken from it (exactly like the EnderChest cycle). A trip only happens once the echest runs out of
    // empties (it's full of filled shulkers) — detected the moment the last empty is used, with a clean
    // inventory, so the bot never keeps mining and packs blocks before there's room to extract. The trip
    // walks to the nearest DEPOSIT chest FIRST with an empty inventory (the filled shulkers stay safe in
    // the global echest until the bot is there — a death en route can't strand them), then at the chest
    // EXTRACTs the filled shulkers out of the echest (place echest -> open -> pull -> break) and dumps
    // them in. If refill-empties is on it then walks to the nearest SUPPLY chest — a separate chest — and
    // takes ONLY as many empties as will fit in the echest after the deposit, STOCKs those straight into
    // the echest, and heads back to mining. Every leg has a stuck-timeout that moves on to the next chest
    // or pauses, so a wrong/blocked/out-of-range chest can't hang the run.

    private boolean hasAnyEmptyShulker() {
        return countShulkers(this::isEmptyShulkerInInv) > 0;
    }

    /**
     * Begin a deposit trip: walk to the nearest deposit chest FIRST — the filled shulkers stay in the
     * ender chest (global) until the bot is standing at the chest, so a death en route can't strand them.
     */
    private void beginDepositTrip() {
        stopMining();
        triedChests.clear();
        depositTravelTicks = 0;
        lastTravelPos = null;
        tripExtracted = false;
        tripRefilled = false;
        echestFreeAfterExtract = 0;
        go(State.DEPOSIT);
        if (countItem(Items.ENDER_CHEST) == 0) {
            pause("背包里没有末影箱，无法打开潜影盒缓冲区。");
            return;
        }
        depositChest = nearestChest(depositChestList());
        if (depositChest == null) {
            pause(noChestMsg(depositChestList(), "deposit"));
            return;
        }
        setDepositPhase(DepositPhase.PATH_TO_DEPOSIT);
        info("存放行程：正走向位于 %d, %d, %d 的存放箱（在到达之前，满载潜影盒会一直安全地留在末影箱里）。",
            depositChest.getX(), depositChest.getY(), depositChest.getZ());
    }

    /**
     * Empties to take this trip: capped to what will fit in the echest after the deposit (and empties-per-trip).
     */
    private int tripEmptiesTarget() {
        return Math.min(emptiesPerTrip.get(), echestFreeAfterExtract);
    }

    /**
     * Go stock carried empties into the echest, or finish the trip if there are none.
     */
    private void gotoStockOrDone() {
        if (countShulkers(this::isEmptyShulkerInInv) > 0 && countItem(Items.ENDER_CHEST) > 0) {
            tripRefilled = true;                 // we obtained empties; they'll be stocked into the echest
            setDepositPhase(DepositPhase.STOCK_PLACE);
        } else setDepositPhase(DepositPhase.DONE);
    }

    /**
     * After the filled shulkers are dumped: refill empties (if wanted and the echest has room), else stock/finish.
     */
    private void afterDeposit() {
        if (!finishAfterDeposit && refillEmpties.get()
            && tripEmptiesTarget() > 0
            && countShulkers(this::isEmptyShulkerInInv) < tripEmptiesTarget()) {
            startSupplyLeg();
        } else {
            gotoStockOrDone();
        }
        timer = nextDelay();
    }

    // ----- EXTRACT leg (standing at the deposit chest): place the echest, pull the filled loot shulkers out, break it -----

    private void tickPullPlace() {
        switch (tickPlace(s -> s.getItem() == Items.ENDER_CHEST)) {
            case DONE -> {
                placedEchest = pendingPlace;
                dbg("已放置末影箱于 %s（取出）", placedEchest.toShortString());
                setDepositPhase(DepositPhase.PULL_OPEN);
                timer = nextDelay();
            }
            case FAILED -> pause("无法放置末影箱来取出装满的潜影盒。");
            case BUSY -> {
            }
        }
    }

    private void tickPullOpen() {
        if (step == 0) {
            openBlock(placedEchest);
            step = 1;
            timer = nextDelay();
        } else if (isContainerOpen()) {
            setDepositPhase(DepositPhase.PULL_FILLED);
            timer = nextDelay();
        } else if (++attempts >= 20) pause("末影箱未能打开（正在取出装满的潜影盒）。");
        else timer = nextDelay();
    }

    /**
     * Pull filled loot shulkers (NOT the tool-shulker) out of the open echest, one per tick.
     */
    private void tickPullFilled() {
        if (!isContainerOpen()) {
            pause("末影箱意外关闭（正在取出装满的潜影盒）。");
            return;
        }
        ScreenHandler h = mc.player.currentScreenHandler;
        int slot = findContainerSlot(h, this::isLootFilledShulker);
        if (slot < 0 || (emptyMainSlots() == 0 && freeHotbarSlot() == -1)) {   // pulled them all (or inventory full, rare)
            echestFreeAfterExtract = echestFreeSlots(h);                        // record how many empties may be refilled
            setDepositPhase(DepositPhase.PULL_CLOSE);
            timer = nextDelay();
            return;
        }
        quickMove(h, slot);                   // echest -> player inventory
        timer = fillMoveDelay();
    }

    private void tickPullClose() {
        closeScreen();
        setDepositPhase(DepositPhase.PULL_BREAK);
        timer = nextDelay();
    }

    private void tickPullBreak() {
        if (!breakAndCollectEchest()) return; // break + chase the ender chest drop before dumping
        tripExtracted = true;
        if (countShulkers(this::isLootFilledShulker) > 0) {
            setDepositPhase(DepositPhase.OPEN_DEPOSIT);  // open the deposit chest and dump them
            timer = nextDelay();
        } else {
            afterDeposit();                              // echest held no filled shulkers (edge) — skip the dump
        }
    }

    // ----- STOCK leg: put the refilled empty shulkers into the ender chest (so the echest stays the field supply) -----

    private void tickStockPlace() {
        switch (tickPlace(s -> s.getItem() == Items.ENDER_CHEST)) {
            case DONE -> {
                placedEchest = pendingPlace;
                dbg("已放置末影箱于 %s（存入）", placedEchest.toShortString());
                setDepositPhase(DepositPhase.STOCK_OPEN);
                timer = nextDelay();
            }
            case FAILED -> pause("无法放置末影箱来存入空潜影盒。");
            case BUSY -> {
            }
        }
    }

    private void tickStockOpen() {
        if (step == 0) {
            openBlock(placedEchest);
            step = 1;
            timer = nextDelay();
        } else if (isContainerOpen()) {
            setDepositPhase(DepositPhase.STOCK_EMPTIES);
            timer = nextDelay();
        } else if (++attempts >= 20) pause("末影箱未能打开（正在存入空潜影盒）。");
        else timer = nextDelay();
    }

    /**
     * Push carried empty shulkers into the open echest, one per tick (they fit — the take was capped to the free space).
     */
    private void tickStockEmpties() {
        if (!isContainerOpen()) {
            pause("末影箱意外关闭（正在存入空潜影盒）。");
            return;
        }
        ScreenHandler h = mc.player.currentScreenHandler;
        int playerSlot = findPlayerSlotInContainer(h, this::isEmptyShulkerStack);
        if (playerSlot < 0 || !containerHasRoomFor(h, h.slots.get(playerSlot).getStack())) { // all stocked (or echest full)
            setDepositPhase(DepositPhase.STOCK_CLOSE);
            timer = nextDelay();
            return;
        }
        quickMove(h, playerSlot);
        timer = fillMoveDelay();
    }

    private void tickStockClose() {
        closeScreen();
        setDepositPhase(DepositPhase.STOCK_BREAK);
        timer = nextDelay();
    }

    private void tickStockBreak() {
        if (!breakAndCollectEchest()) return; // break + chase the ender chest drop before finishing the trip
        setDepositPhase(DepositPhase.DONE);
        timer = nextDelay();
    }

    private String noChestMsg(List<BlockPos> list, String kind) {
        return list.isEmpty()
            ? "尚未标记任何" + kind + "箱——瞄准一个箱子并按下对应的标记按键。"
            : "附近没有可用的" + kind + "箱。";
    }

    /**
     * Advance to a deposit sub-phase, resetting the shared step/attempts counters.
     */
    private void setDepositPhase(DepositPhase p) {
        if (p != depositPhase) dbg("存放阶段 %s -> %s", depositPhase, p);
        depositPhase = p;
        step = 0;
        attempts = 0;
    }

    private void tickDeposit() {
        switch (depositPhase) {
            case PATH_TO_DEPOSIT, PATH_TO_SUPPLY -> tickDepositTravel();
            case PULL_PLACE -> tickPullPlace();
            case PULL_OPEN -> tickPullOpen();
            case PULL_FILLED -> tickPullFilled();
            case PULL_CLOSE -> tickPullClose();
            case PULL_BREAK -> tickPullBreak();
            case OPEN_DEPOSIT, OPEN_SUPPLY -> tickDepositOpen();
            case DEPOSIT_FILLED -> tickDepositFilled();
            case TAKE_EMPTIES -> tickTakeEmpties();
            case STOCK_PLACE -> tickStockPlace();
            case STOCK_OPEN -> tickStockOpen();
            case STOCK_EMPTIES -> tickStockEmpties();
            case STOCK_CLOSE -> tickStockClose();
            case STOCK_BREAK -> tickStockBreak();
            case CLOSE_DEPOSIT -> {
                closeScreen();
                afterDeposit();
            }
            case CLOSE_SUPPLY -> {
                closeScreen();
                gotoStockOrDone();
                timer = nextDelay();
            }
            default -> { // DONE: head back to mining (clearArea re-paths to the box). Guard against spinning.
                if (finishAfterDeposit) {           // bounded-area final trip: last haul delivered, stop now
                    finishAfterDeposit = false;
                    doneReason = "自定义区域已完全清空";
                    go(State.DONE);
                    return;
                }
                if (depositActive && !tripRefilled) {
                    // trip stocked no empties into the echest (supply empty / refill off) -> can't keep mining.
                    // Pause now rather than mine a full load of blocks first and get stuck with no empty to pack.
                    pause(refillEmpties.get()
                        ? "空潜影盒已用尽——所有补给箱都没有空盒。"
                        : "空潜影盒已用尽，且未开启从补给箱补充。");
                    return;
                }
                dbg("存放行程完成——继续挖掘");
                go(State.MINING);
                startMining();
            }
        }
    }

    /**
     * Walk to depositChest (both legs); on arrival open it, on a stuck walk try the next chest.
     */
    private void tickDepositTravel() {
        boolean supplyLeg = depositPhase == DepositPhase.PATH_TO_SUPPLY;
        if (step == 0) {
            if (!pathToNear(depositChest, 2)) {
                pause("无法开始寻路前往箱子。");
                return;
            }
            step = 1;
            lastTravelPos = null;
            depositTravelTicks = 0;
            return; // poll arrival each tick (no packets)
        }
        if (Math.sqrt(mc.player.getBlockPos().getSquaredDistance(depositChest)) <= 4.0) {
            baritone.getPathingBehavior().cancelEverything();
            if (supplyLeg) setDepositPhase(DepositPhase.OPEN_SUPPLY);
                // first time at a deposit chest: pull the filled shulkers out of the echest here; if we've
                // already extracted (moved on to another deposit chest because the first filled up), just open it.
            else setDepositPhase(tripExtracted ? DepositPhase.OPEN_DEPOSIT : DepositPhase.PULL_PLACE);
            timer = nextDelay();
            return;
        }
        BlockPos p = mc.player.getBlockPos();
        if (lastTravelPos == null || !p.equals(lastTravelPos)) {
            lastTravelPos = p;
            depositTravelTicks = 0;
        } else if (++depositTravelTicks > TRAVEL_STALL_TICKS) {
            warning("无法到达该%s箱（%d 秒内没有移动）——尝试下一个。", supplyLeg ? "补给" : "存放", TRAVEL_STALL_TICKS / 20);
            baritone.getPathingBehavior().cancelEverything();
            tryNextChest(supplyLeg);
        }
    }

    /**
     * Open depositChest; on failure try the next chest of this leg.
     */
    private void tickDepositOpen() {
        boolean supplyLeg = depositPhase == DepositPhase.OPEN_SUPPLY;
        if (step == 0) {
            openBlock(depositChest);
            step = 1;
            timer = nextDelay();
        } else if (isContainerOpen()) {
            setDepositPhase(supplyLeg ? DepositPhase.TAKE_EMPTIES : DepositPhase.DEPOSIT_FILLED);
            timer = nextDelay();
        } else if (++attempts >= 20) {
            warning("无法打开该%s箱——尝试下一个。", supplyLeg ? "补给" : "存放");
            tryNextChest(supplyLeg);
        } else timer = nextDelay();
    }

    /**
     * Shift filled loot shulkers into the open deposit chest, one per tick; full -> next chest.
     */
    private void tickDepositFilled() {
        if (!isContainerOpen()) {
            pause("存放箱意外关闭。");
            return;
        }
        ScreenHandler h = mc.player.currentScreenHandler;
        int playerSlot = findPlayerSlotInContainer(h, this::isLootFilledShulker);
        if (playerSlot < 0) {
            setDepositPhase(DepositPhase.CLOSE_DEPOSIT);
            timer = nextDelay();
            return;
        } // all dropped off
        if (!containerHasRoomFor(h, h.slots.get(playerSlot).getStack())) {                                 // this chest is full
            closeScreen();
            tryNextChest(false);
            return;
        }
        quickMove(h, playerSlot);
        timer = fillMoveDelay();
    }

    /**
     * Pull empty shulkers out of the open supply chest, one per tick, up to what will fit in the echest.
     */
    private void tickTakeEmpties() {
        if (!isContainerOpen()) {
            pause("补给箱意外关闭。");
            return;
        }
        // only take as many empties as will fit in the (now mostly empty) ender chest after the deposit
        if (countShulkers(this::isEmptyShulkerInInv) >= tripEmptiesTarget()) {
            setDepositPhase(DepositPhase.CLOSE_SUPPLY);
            timer = nextDelay();
            return;
        }
        if (emptyMainSlots() == 0 && freeHotbarSlot() == -1) {
            setDepositPhase(DepositPhase.CLOSE_SUPPLY);
            timer = nextDelay();
            return;
        } // inventory full
        ScreenHandler h = mc.player.currentScreenHandler;
        int slot = findContainerSlot(h, this::isEmptyShulker);
        if (slot < 0) {                                                  // this supply chest is out of empties
            closeScreen();
            triedChests.add(depositChest);
            BlockPos next = nearestChest(supplyChestList());
            if (next == null) {
                gotoStockOrDone();
                timer = nextDelay();
                return;
            } // stock what we already grabbed
            depositChest = next;
            depositTravelTicks = 0;
            lastTravelPos = null;
            setDepositPhase(DepositPhase.PATH_TO_SUPPLY);
            timer = nextDelay();
            return;
        }
        quickMove(h, slot);                                              // container -> player inventory
        timer = fillMoveDelay();
    }

    /**
     * Start the supply leg (refill empties) by routing to the nearest supply chest.
     */
    private void startSupplyLeg() {
        triedChests.clear();
        BlockPos s = nearestChest(supplyChestList());
        if (s == null) {
            // No reachable supply chest: stock any empties we already carry, else pause.
            if (hasAnyEmptyShulker()) gotoStockOrDone();
            else pause(noChestMsg(supplyChestList(), "supply"));
            return;
        }
        depositChest = s;
        depositTravelTicks = 0;
        lastTravelPos = null;
        setDepositPhase(DepositPhase.PATH_TO_SUPPLY);
    }

    /**
     * A chest of the current leg was full/unreachable: try the next nearest, else finish or pause.
     */
    private void tryNextChest(boolean supplyLeg) {
        triedChests.add(depositChest);
        BlockPos next = nearestChest(supplyLeg ? supplyChestList() : depositChestList());
        if (next == null) {
            if (supplyLeg) {
                if (hasAnyEmptyShulker()) gotoStockOrDone();
                else pause("没有可达的补给箱存有空潜影盒。");
            } else {
                if (countShulkers(this::isLootFilledShulker) == 0) gotoStockOrDone();
                else pause("没有可达且有空间的存放箱。");
            }
            return;
        }
        depositChest = next;
        depositTravelTicks = 0;
        lastTravelPos = null;
        setDepositPhase(supplyLeg ? DepositPhase.PATH_TO_SUPPLY : DepositPhase.PATH_TO_DEPOSIT);
        timer = nextDelay();
    }

    /**
     * Path the bot to within {@code range} blocks of {@code pos} using Baritone's GoalNear. GoalNear's
     * constructor takes a BlockPos (an MC type the unmapped runtime Baritone names differently), so the
     * goal is built reflectively — the same reason {@link #callClearArea} is. The process call itself
     * uses Baritone API types directly (those resolve fine at runtime, like getBuilderProcess()).
     */
    private boolean pathToNear(BlockPos pos, int range) {
        try {
            Class<?> goalNear = Class.forName("baritone.api.pathing.goals.GoalNear");
            Object goal = goalNear.getConstructor(BlockPos.class, int.class).newInstance(pos, range);
            baritone.getCustomGoalProcess().setGoalAndPath((baritone.api.pathing.goals.Goal) goal);
            return true;
        } catch (Exception e) {
            dbg("pathToNear 反射调用失败：%s", e.toString());
            return false;
        }
    }

    /**
     * Path the bot to stand ON {@code pos} (Baritone's GoalBlock — exact block, not "near"). Used to
     * vacuum drops: the bot walks right onto/through the item's block so vanilla pickup fires even when
     * 2b's pickup physics won't grab it from a block away. Reflective for the same reason as pathToNear.
     */
    private boolean pathToBlock(BlockPos pos) {
        try {
            Class<?> goalBlock = Class.forName("baritone.api.pathing.goals.GoalBlock");
            Object goal = goalBlock.getConstructor(BlockPos.class).newInstance(pos);
            baritone.getCustomGoalProcess().setGoalAndPath((baritone.api.pathing.goals.Goal) goal);
            return true;
        } catch (Exception e) {
            dbg("pathToBlock 反射调用失败：%s", e.toString());
            return false;
        }
    }

    // ---------------- Placement sub-routine (3 ticks: select, place, swapBack) ----------------

    /**
     * Desync-safe placement of the item matching {@code pred}. Picks a spot, makes sure the
     * item is in the HOTBAR (shift-clicked pulls land in main inventory, which InvUtils.swap
     * can't select — this was the "shulker stuck in main inventory" bug), then places it.
     * Uses {@link #step}, so the caller must be a dedicated state; {@link #pendingPlace} holds
     * the spot on DONE. Every dead end returns FAILED so the caller can pause + recover.
     */
    private Place tickPlace(java.util.function.Predicate<ItemStack> pred) {
        switch (step) {
            case 0 -> { // choose a spot
                placeTried.clear();
                pendingPlace = findPlacementSpot(placeTried);
                if (pendingPlace == null) {
                    placeFail = "机器人身旁没有空位";
                    return Place.FAILED;
                }
                step = 1;
                attempts = 0;
                timer = nextDelay();
                return Place.BUSY;
            }
            case 1 -> { // ensure the item is in the hotbar (so InvUtils/BlockUtils can select + place it)
                if (InvUtils.findInHotbar(pred).found()) {
                    step = 3;
                    attempts = 0;
                    timer = nextDelay();
                    return Place.BUSY;
                }
                int free = freeHotbarSlot();
                if (free != -1) {                                 // a free hotbar slot -> simple move
                    FindItemResult any = InvUtils.find(pred);
                    if (!any.found()) {
                        placeFail = "找不到该物品";
                        return Place.FAILED;
                    }
                    InvUtils.move().from(any.slot()).toHotbar(free);
                    attempts = 0;
                    step = 2;
                    timer = nextDelay();
                    return Place.BUSY;
                }
                // Hotbar full: SWAP the item (from the main inventory) into a hotbar slot, displacing a
                // target block or a spare shulker/ender chest — which just moves to the item's old main slot.
                // Nothing is dropped (so it can't loop on re-pickup), nothing is lost, and tools/food are
                // never displaced. Works no matter how full the inventory is.
                int srcMain = mainSlotMatching(pred);
                if (srcMain == -1) {
                    placeFail = "物品不在主背包中，无法移入快捷栏";
                    return Place.FAILED;
                }
                int hbSlot = hotbarSwapSlot();
                if (hbSlot == -1) {
                    placeFail = "快捷栏全是工具/食物——没有槽位可供腾挪";
                    return Place.FAILED;
                }
                mc.interactionManager.clickSlot(mc.player.playerScreenHandler.syncId, srcMain, hbSlot, SlotActionType.SWAP, mc.player);
                attempts = 0;
                step = 2;
                timer = nextDelay();
                return Place.BUSY;
            }
            case 2 -> { // wait for the move/swap to land
                if (InvUtils.findInHotbar(pred).found()) {
                    step = 3;
                    attempts = 0;
                } else if (++attempts >= 5) {
                    placeFail = "物品始终未能进入快捷栏";
                    return Place.FAILED;
                }
                timer = nextDelay();
                return Place.BUSY;
            }
            default -> { // 3: place from the hotbar (BlockUtils.place selects + places + restores)
                FindItemResult hb = InvUtils.findInHotbar(pred);
                if (hb.found() && BlockUtils.place(pendingPlace, hb, true, 0, true)) {
                    timer = nextDelay();
                    return Place.DONE;
                }
                if (++attempts >= 4) { // this spot won't take the block — blacklist it and try another
                    placeTried.add(pendingPlace);
                    BlockPos next = findPlacementSpot(placeTried);
                    if (next == null) {
                        placeFail = "附近所有空位都无法放置";
                        return Place.FAILED;
                    }
                    dbg("在 %s 放置失败——尝试位置 %s", pendingPlace.toShortString(), next.toShortString());
                    pendingPlace = next;
                    attempts = 0;
                }
                timer = nextDelay();
                return Place.BUSY;
            }
        }
    }

    // ---------------- Baritone control ----------------

    private void startMining() {
        startClearArea(); // stock Baritone BuilderProcess quarry of the current chunk box
    }

    private void stopMining() {
        if (baritone != null) {
            baritone.getMineProcess().cancel();        // legacy safety (no-op if unused)
            baritone.getBuilderProcess().onLostControl(); // cancel any active clearArea quarry
            baritone.getPathingBehavior().cancelEverything();
        }
        // A pause (hazard/hunger/explicit) can preempt a break mid-swing and the cycle resumes from MINING,
        // so clear the break/pickup tracker — the next cycle's break must re-snapshot, not reuse a stale one.
        pickupSnapshotTaken = false;
        pickupBreakTicks = 0;
    }

    // ----- Outward chunk spiral -----

    /**
     * Work out the mining bounds for this run, for the non-corner cases. Unbounded =>
     * areaLimited=false (infinite spiral from the activation chunk). ChunksFromStart => a
     * width x length chunk box centred on the activation chunk, Y from min-y-level up to the
     * activation level. CornerSelect resolves its own bounds in {@link #resolveAreaFromCorners()}.
     * Either way the quarry ceiling is captured from the player's current Y so the box never
     * chases the player downward.
     */
    private void resolveArea() {
        BlockPos fp = mc.player.getBlockPos();
        int startChunkCX = fp.getX() >> 4;
        int startChunkCZ = fp.getZ() >> 4;
        quarryTopY = fp.getY() + 1;

        if (limitArea.get() && areaMode.get() == AreaMode.ChunksFromStart) {
            areaLimited = true;
            int w = areaWidthChunks.get(), l = areaLengthChunks.get();
            if (areaAnchor.get() == AreaAnchor.Corner) {
                // Activation chunk is a corner; extend the box in the player's horizontal facing.
                int[] dir = facingExtend();
                if (dir[0] >= 0) {
                    gridCxMin = startChunkCX;
                    gridCxMax = startChunkCX + w - 1;
                } else {
                    gridCxMax = startChunkCX;
                    gridCxMin = startChunkCX - (w - 1);
                }
                if (dir[1] >= 0) {
                    gridCzMin = startChunkCZ;
                    gridCzMax = startChunkCZ + l - 1;
                } else {
                    gridCzMax = startChunkCZ;
                    gridCzMin = startChunkCZ - (l - 1);
                }
            } else { // Center: activation chunk in the middle of the box
                gridCxMin = startChunkCX - (w - 1) / 2;
                gridCxMax = gridCxMin + w - 1;
                gridCzMin = startChunkCZ - (l - 1) / 2;
                gridCzMax = gridCzMin + l - 1;
            }
            areaMinX = gridCxMin << 4;
            areaMaxX = (gridCxMax << 4) + 15;
            areaMinZ = gridCzMin << 4;
            areaMaxZ = (gridCzMax << 4) + 15;
            areaMinY = minYLevel.get();
            areaMaxY = quarryTopY;
            startCX = (gridCxMin + gridCxMax) >> 1; // spiral centre = grid centre (Baritone paths there)
            startCZ = (gridCzMin + gridCzMax) >> 1;
        } else {
            areaLimited = false;
            areaMinY = minYLevel.get();
            areaMaxY = quarryTopY; // for the debug block counter only
            startCX = startChunkCX;
            startCZ = startChunkCZ;
        }
        dbg("区域解析：受限=%b 模式=%s Y[%d..%d] 螺旋中心[%d,%d]%s",
            areaLimited, areaMode.get(), areaMinY, areaMaxY, startCX, startCZ,
            areaLimited ? String.format(" 区块网格 x[%d..%d] z[%d..%d]", gridCxMin, gridCxMax, gridCzMin, gridCzMax) : "");
    }

    /**
     * CornerSelect: turn the two marked corners into the bounded box + spiral centre.
     */
    private void resolveAreaFromCorners() {
        areaLimited = true;
        areaMinX = Math.min(corner1.getX(), corner2.getX());
        areaMaxX = Math.max(corner1.getX(), corner2.getX());
        areaMinZ = Math.min(corner1.getZ(), corner2.getZ());
        areaMaxZ = Math.max(corner1.getZ(), corner2.getZ());
        int yLo = Math.min(corner1.getY(), corner2.getY());
        int yHi = Math.max(corner1.getY(), corner2.getY());
        areaMinY = Math.max(yLo, minYLevel.get()); // never below the bedrock-floor guard
        areaMaxY = yHi;
        gridCxMin = areaMinX >> 4;
        gridCxMax = areaMaxX >> 4;
        gridCzMin = areaMinZ >> 4;
        gridCzMax = areaMaxZ >> 4;
        startCX = (gridCxMin + gridCxMax) >> 1; // spiral centre = middle chunk of the grid
        startCZ = (gridCzMin + gridCzMax) >> 1;
        dbg("由对角解析区域：选区 x[%d..%d] y[%d..%d] z[%d..%d] 区块网格 x[%d..%d] z[%d..%d] 中心[%d,%d]",
            areaMinX, areaMaxX, areaMinY, areaMaxY, areaMinZ, areaMaxZ, gridCxMin, gridCxMax, gridCzMin, gridCzMax, startCX, startCZ);
    }

    // ---------------- Pre-mining resource scan (HUD) ----------------

    /**
     * Scan the mining area ONCE (at activation, before mining) and publish the most-abundant blocks/ores
     * to {@link ScanData} for the Resource Scan HUD. The footprint is EXACTLY the area being mined: for a
     * limited area it's the resolved box [areaMin..areaMax]; for the unbounded spiral it's just the chunk
     * the run starts in (there's no finite area to total). The vertical span is the mining band
     * [floor..maxY] — never above the area's maxY. Only loaded chunks are read (we can't see ungenerated
     * ones client-side), and a block budget caps the work so a huge area can't freeze the game.
     */
    private void runChunkScan() {
        if (mc.world == null) return;
        int topY = areaLimited ? areaMaxY : quarryTopY;        // never higher than the area's maxY
        int botY = areaLimited ? areaMinY : minYLevel.get();
        int x1, z1, x2, z2;
        if (areaLimited) {
            x1 = areaMinX;
            z1 = areaMinZ;
            x2 = areaMaxX;
            z2 = areaMaxZ;
        } else {
            int bx = startCX << 4, bz = startCZ << 4;
            x1 = bx;
            z1 = bz;
            x2 = bx + 15;
            z2 = bz + 15;
        }

        java.util.HashMap<Block, Integer> counts = new java.util.HashMap<>();
        int chunksScanned = 0;
        long budget = 0;
        final long BUDGET_MAX = 16_000_000L;                   // hard cap on blocks visited (anti-freeze)
        BlockPos.Mutable p = new BlockPos.Mutable();

        for (int cx = (x1 >> 4); cx <= (x2 >> 4); cx++) {
            for (int cz = (z1 >> 4); cz <= (z2 >> 4); cz++) {
                var chunk = mc.world.getChunkManager().getChunk(cx, cz, ChunkStatus.FULL, false);
                if (chunk == null) continue;                   // not loaded — can't read it client-side
                chunksScanned++;
                int bxMin = Math.max(x1, cx << 4), bxMax = Math.min(x2, (cx << 4) + 15);
                int bzMin = Math.max(z1, cz << 4), bzMax = Math.min(z2, (cz << 4) + 15);
                for (int bx = bxMin; bx <= bxMax; bx++) {
                    for (int bz = bzMin; bz <= bzMax; bz++) {
                        for (int by = botY; by <= topY; by++) {
                            if (++budget > BUDGET_MAX) {
                                publishScan(counts, chunksScanned, botY, topY);
                                return;
                            }
                            p.set(bx, by, bz);
                            var st = chunk.getBlockState(p);
                            if (st.isAir()) continue;          // ignore air (it dominates a quarry otherwise)
                            Block b = st.getBlock();
                            if (b == Blocks.WATER || b == Blocks.LAVA) {
                                if (!st.getFluidState().isStill()) continue; // count only SOURCE fluids, skip flowing
                            }
                            counts.merge(b, 1, Integer::sum);
                        }
                    }
                }
            }
        }
        publishScan(counts, chunksScanned, botY, topY);
    }

    /**
     * Rank the tallied blocks into the top 3 non-ore blocks + top 5 ores and hand them to the HUD.
     */
    private void publishScan(java.util.Map<Block, Integer> counts, int chunks, int botY, int topY) {
        List<java.util.Map.Entry<Block, Integer>> blockE = new java.util.ArrayList<>();
        List<java.util.Map.Entry<Block, Integer>> oreE = new java.util.ArrayList<>();
        for (var e : counts.entrySet()) (isOreBlock(e.getKey()) ? oreE : blockE).add(e);
        java.util.Comparator<java.util.Map.Entry<Block, Integer>> byCountDesc =
            (a, b) -> Integer.compare(b.getValue(), a.getValue());
        blockE.sort(byCountDesc);
        oreE.sort(byCountDesc);

        List<ScanData.Count> blocks = new java.util.ArrayList<>();
        List<ScanData.Count> ores = new java.util.ArrayList<>();
        for (int i = 0; i < Math.min(3, blockE.size()); i++) blocks.add(toCount(blockE.get(i)));
        for (int i = 0; i < Math.min(5, oreE.size()); i++) ores.add(toCount(oreE.get(i)));

        ScanData.topBlocks = blocks;
        ScanData.topOres = ores;
        ScanData.summary = String.format("%d chunk%s · y%d..%d", chunks, chunks == 1 ? "" : "s", botY, topY);
        ScanData.valid = true;
        dbg("区块扫描：%d 个区块，y[%d..%d]，%d 种方块（%d 种矿石）", chunks, botY, topY, counts.size(), oreE.size());
        info("预扫描完成（%d 个区块）——请查看“资源扫描”HUD 元素。", chunks);
    }

    private ScanData.Count toCount(java.util.Map.Entry<Block, Integer> e) {
        return new ScanData.Count(e.getKey().getName().getString(), e.getValue());
    }

    /**
     * An ore for the scan: any "*_ore" block (coal/iron/.../deepslate & nether variants), plus ancient debris.
     */
    private boolean isOreBlock(Block b) {
        if (b == Blocks.ANCIENT_DEBRIS) return true;
        return Registries.BLOCK.getId(b).getPath().contains("_ore");
    }

    /**
     * Reset the outward-square spiral stepper to the centre (startCX/startCZ) and clear the per-pass
     * clear-area cursor. Called at the start of the run AND at the start of each new horizontal layer,
     * so every layer re-sweeps the whole area's chunks from the centre out.
     */
    private void resetSpiralStepper() {
        spX = 0;
        spZ = 0;
        spDir = 0;
        spSegLen = 1;
        spSegLeft = 1;
        spSegDone = 0;
        curCX = startCX;
        curCZ = startCZ;
        subBoxes.clear();
        subBoxIdx = 0;
        areaChunksDone = 0;
    }

    /**
     * Seed the whole run: reset the spiral, the stall watch, and start at the TOP layer (descends down).
     */
    private void seedSpiral() {
        resetSpiralStepper();
        clearAreaStarted = false;
        clearAreaStallTicks = 0;
        lastClearPos = null;
        unstickPos = null;
        unstickTicks = 0;
        unstickBlocksDone = 0;
        subBoxRetries = 0;
        areaComplete = false;
        curLayerTopY = areaMaxY;               // bounded: sweep from the top layer downward
        areaChunksTotal = areaLimited
            ? (gridCxMax - gridCxMin + 1) * (gridCzMax - gridCzMin + 1)
            : 0;
        dbg("螺旋初始化：中心[%d,%d] 区域总区块数=%d 顶层Y=%d 分层高度=%d", startCX, startCZ, areaChunksTotal, curLayerTopY, layerThickness());
    }

    /**
     * Vertical thickness of each top-down horizontal layer (bounded areas), clamped to >= 1.
     */
    private int layerThickness() {
        return Math.max(1, areaLayerHeight.get());
    }

    /**
     * Y floor of the layer currently being swept (bounded), clamped to the area floor.
     */
    private int curLayerBottomY() {
        return Math.max(areaMinY, curLayerTopY - layerThickness() + 1);
    }

    /**
     * Sign (+1/-1) of the player's horizontal facing on each axis {x, z}, used by the Corner anchor to
     * extend the box in the direction the player is looking. Derived from yaw only (ignores pitch, so
     * looking up/down doesn't collapse the direction). East = +X, South = +Z.
     */
    private int[] facingExtend() {
        double yaw = Math.toRadians(mc.player.getYaw());
        double lx = -Math.sin(yaw);
        double lz = Math.cos(yaw);
        return new int[]{lx >= 0 ? 1 : -1, lz >= 0 ? 1 : -1};
    }

    // ----- ClearArea engine: stock BuilderProcess quarry of one chunk box at a time -----

    /**
     * Issue a clearArea for the current spiral chunk. Unbounded: the whole chunk box, Y floor..quarry
     * ceiling. Bounded: the chunk box CLAMPED to the area bounds, so an edge chunk never breaks a block
     * outside your box (and Y spans the area's own floor..ceiling).
     */
    private void startClearArea() {
        int bx = curCX << 4, bz = curCZ << 4;
        int x1 = bx, x2 = bx + 15, z1 = bz, z2 = bz + 15;
        if (areaLimited) {
            x1 = Math.max(x1, areaMinX);
            x2 = Math.min(x2, areaMaxX);
            z1 = Math.max(z1, areaMinZ);
            z2 = Math.min(z2, areaMaxZ);
        }
        buildSubBoxes(x1, z1, x2, z2);
        subBoxIdx = 0;
        subBoxRetries = 0;
        issueSubBox();
        clearAreaStarted = true;
    }

    /**
     * Divide a chunk's clamped XZ footprint into clear-box-size × clear-box-size cells (row-major).
     */
    private void buildSubBoxes(int x1, int z1, int x2, int z2) {
        subBoxes.clear();
        int s = Math.max(1, clearBoxSize.get());
        for (int sx = x1; sx <= x2; sx += s) {
            for (int sz = z1; sz <= z2; sz += s) {
                subBoxes.add(new int[]{sx, sz, Math.min(sx + s - 1, x2), Math.min(sz + s - 1, z2)});
            }
        }
        if (subBoxes.isEmpty()) subBoxes.add(new int[]{x1, z1, x2, z2}); // safety (degenerate bounds)
    }

    /**
     * Issue clearArea for the current sub-box, and reset the stall watch. Bounded areas mine ONE
     * horizontal layer at a time (the [curLayerBottomY..curLayerTopY] slice), so the whole area's top
     * is swept before descending — the unbounded spiral still clears the full Y band per chunk.
     */
    private void issueSubBox() {
        int y1 = areaLimited ? curLayerBottomY() : minYLevel.get();
        int y2 = areaLimited ? curLayerTopY : quarryTopY;
        int[] b = subBoxes.get(subBoxIdx);
        callClearArea(new BlockPos(b[0], y1, b[1]), new BlockPos(b[2], y2, b[3]));
        clearAreaStallTicks = 0;
        lastClearPos = mc.player.getBlockPos();
        dbg("clearArea 区块 [%d,%d] 子区域 %d/%d x[%d..%d] z[%d..%d] y[%d..%d]",
            curCX, curCZ, subBoxIdx + 1, subBoxes.size(), b[0], b[2], b[1], b[3], y1, y2);
    }

    /**
     * Drive the ClearArea engine: when the builder finishes a chunk box it goes inactive — advance
     * the spiral and start the next. While it's working, watch for a genuine stall (bot hasn't moved
     * for a while = an unreachable pocket) and skip the chunk so it can never hang.
     */
    private void tickClearAreaMining() {
        if (!baritone.getBuilderProcess().isActive()) {
            if (clearAreaStarted) {
                if (retrySubBoxIfDirty(false))
                    return;   // lag spike left blocks standing -> re-run the box before advancing
                beginCollect(false);          // sub-box cleared; vacuum its drops, then next sub-box / chunk
            } else {
                startClearArea();             // very first chunk of the run
                timer = nextDelay();
            }
            return;
        }
        // builder is working — detect a true stall via lack of movement (not just slow progress)
        BlockPos pos = mc.player.getBlockPos();
        if (lastClearPos == null || !pos.equals(lastClearPos)) {
            lastClearPos = pos;
            clearAreaStallTicks = 0;
            unstickBlocksDone = 0;            // the bot moved = progress; reset the assist budget
        } else if (++clearAreaStallTicks > CLEARAREA_STALL_TICKS) {
            if (retrySubBoxIfDirty(true))
                return;        // stalled, but blocks remain & retries left -> retry instead of skipping
            warning("clearArea 在区块 [%d, %d] 子区域 %d/%d 上卡住（%d 秒没有移动）——跳过。",
                curCX, curCZ, subBoxIdx + 1, subBoxes.size(), CLEARAREA_STALL_TICKS / 20);
            dbg("clearArea 卡住：跳过区块 [%d,%d] 子区域 %d", curCX, curCZ, subBoxIdx + 1);
            baritone.getBuilderProcess().onLostControl();
            afterSubBox(true);
        } else if (clearAreaStallTicks == UNSTICK_STALL_TICKS && unstickBlocksDone < UNSTICK_MAX_BLOCKS) {
            // 3s stalled and we still have assist budget: Baritone is re-issuing START on a block it can't
            // finish (fence/edge block at low reach). Take over and HOLD the break ourselves before the 10s skip.
            BlockPos stuck = findStuckBlock();
            if (stuck != null) {
                dbg("clearArea 卡住 %d 秒于 [%d,%d]——对 %s 启动手动破坏辅助", UNSTICK_STALL_TICKS / 20, curCX, curCZ, stuck.toShortString());
                baritone.getBuilderProcess().onLostControl();
                baritone.getPathingBehavior().cancelEverything();
                unstickPos = stuck;
                unstickTicks = 0;
                go(State.UNSTICK);
            } else {
                dbg("clearArea 卡住辅助：机器人触及范围内没有可破坏的方块——等待跳过计时器");
            }
        }
    }

    // ----- UNSTICK: hold a break on the block Baritone stalled on, then hand the sub-box back -----

    /**
     * Drive the manual-break assist one tick. Hold a continuous break on {@link #unstickPos} (rotate +
     * {@link BlockUtils#breakBlock} every tick — one START, progress accumulates, STOP on completion), which
     * isn't subject to the lowered client crosshair reach the way Baritone's mining is. On success (or after
     * a per-block timeout) resume clearArea on the same sub-box; if the assist can't make progress (no block,
     * or budget spent), fall back to the original sub-box skip so the run can never hang.
     */
    private void tickUnstick() {
        if (unstickPos == null) {
            resumeFromUnstick(false);
            return;
        }
        var st = mc.world.getBlockState(unstickPos);
        if (st.isReplaceable() || st.getBlock() == Blocks.BEDROCK) {   // broken (or already gone) — success
            dbg("脱困：已破坏 %s——继续挖掘", unstickPos.toShortString());
            unstickBlocksDone++;
            resumeFromUnstick(true);
            return;
        }
        if (++unstickTicks > UNSTICK_BREAK_TICKS) {                    // couldn't break it in time
            dbg("脱困：无法在 %d 秒内破坏 %s——放弃辅助", UNSTICK_BREAK_TICKS / 20, unstickPos.toShortString());
            resumeFromUnstick(false);
            return;
        }
        BlockUtils.breakBlock(unstickPos, true); // continuous held break — runs every tick, no action-delay
    }

    /**
     * Leave the assist: re-issue the current sub-box to Baritone (on a successful break, with budget left) or
     * fall back to skipping the sub-box (assist failed, or too many assists without the bot moving).
     */
    private void resumeFromUnstick(boolean broke) {
        unstickPos = null;
        unstickTicks = 0;
        go(State.MINING);
        if (broke && unstickBlocksDone < UNSTICK_MAX_BLOCKS) {
            issueSubBox();                       // resume clearArea on the same sub-box (it may now get past the spot)
            timer = nextDelay();
        } else {
            unstickBlocksDone = 0;
            if (baritone != null) baritone.getBuilderProcess().onLostControl();
            afterSubBox(true);                   // original behaviour: skip this sub-box so the run can't hang
        }
    }

    /**
     * The block to hand the manual-break assist: the nearest EXPOSED, breakable, non-bedrock block inside the
     * current sub-box that's within vanilla interaction range (~4.5) of the bot's eyes — i.e. the block
     * Baritone is almost certainly stalled on. Never the block under the bot's feet (don't drop the floor),
     * never below the Y floor. Returns null if nothing reachable (then the normal skip timer handles it).
     */
    private BlockPos findStuckBlock() {
        if (subBoxes.isEmpty() || subBoxIdx >= subBoxes.size()) return null;
        int[] b = subBoxes.get(subBoxIdx);
        BlockPos feet = mc.player.getBlockPos();
        int yLo = Math.max(areaLimited ? curLayerBottomY() : minYLevel.get(), feet.getY() - 5);
        int yHi = Math.min(areaLimited ? curLayerTopY : quarryTopY, feet.getY() + 5);
        Vec3d eye = mc.player.getEyePos();
        double bestSq = UNSTICK_REACH * UNSTICK_REACH;
        BlockPos best = null;
        for (int x = b[0]; x <= b[2]; x++) {
            for (int z = b[1]; z <= b[3]; z++) {
                for (int y = yHi; y >= yLo; y--) {
                    if (y < minYLevel.get()) continue;
                    BlockPos p = new BlockPos(x, y, z);
                    if (p.equals(feet) || p.equals(feet.down())) continue;        // never break the block we stand on
                    var st = mc.world.getBlockState(p);
                    if (st.isReplaceable() || st.getBlock() == Blocks.BEDROCK) continue;
                    if (!isExposed(p))
                        continue;                                  // must touch air to be mineable from here
                    double d = eye.squaredDistanceTo(Vec3d.ofCenter(p));
                    if (d <= bestSq) {
                        bestSq = d;
                        best = p;
                    }
                }
            }
        }
        return best;
    }

    /**
     * A sub-box finished (cleared) or was abandoned (stalled). Move to the next sub-box in this chunk,
     * or — once the chunk's last sub-box is done — hand off to {@link #afterChunk(boolean)} to count the
     * chunk and advance the spiral.
     */
    /**
     * On a sub-box finishing or stalling, verify the quarry actually cleared it. A lag spike can make
     * clearArea report a box done (or give up on a stall) with solid blocks still standing. If leftovers
     * remain and the per-box retry budget isn't spent, re-run the SAME sub-box and return true (the caller
     * should return — we've re-issued it). Otherwise reset the budget and return false so the caller
     * advances/collects/skips as normal. Gated by 'verify-clears'.
     */
    private boolean retrySubBoxIfDirty(boolean stalled) {
        if (!verifyClears.get()) return false;
        if (subBoxRetries >= clearRetries.get() || !subBoxHasLeftovers()) {
            subBoxRetries = 0;
            return false;
        }
        subBoxRetries++;
        if (stalled && baritone != null) baritone.getBuilderProcess().onLostControl();
        info("子区域未完全清空（%s）——正在重试（%d/%d）。", stalled ? "卡住" : "网络卡顿", subBoxRetries, clearRetries.get());
        dbg("验证：区块 [%d,%d] 子区域 %d/%d 仍有残留（%s）——重试 %d/%d",
            curCX, curCZ, subBoxIdx + 1, subBoxes.size(), stalled ? "卡住" : "提前完成", subBoxRetries, clearRetries.get());
        issueSubBox();   // re-run clearArea on the same sub-box (resets the stall watch + lastClearPos)
        timer = nextDelay();
        return true;
    }

    /**
     * True if the current sub-box still holds a solid, breakable block the quarry should have removed.
     * Scans the box's XZ over the active Y band, ignoring air/replaceable blocks, bedrock, and the two
     * blocks under the bot (the floor it stands on, which clearArea breaks last from an adjacent spot).
     * Returns on the first leftover found; cost-capped so a very tall/large box can't stall the tick.
     */
    private boolean subBoxHasLeftovers() {
        if (subBoxes.isEmpty() || subBoxIdx >= subBoxes.size()) return false;
        int[] b = subBoxes.get(subBoxIdx);
        int y1 = areaLimited ? curLayerBottomY() : minYLevel.get();
        int y2 = areaLimited ? curLayerTopY : quarryTopY;
        BlockPos feet = mc.player.getBlockPos();
        int scanned = 0;
        for (int y = y2; y >= y1; y--) {
            for (int x = b[0]; x <= b[2]; x++) {
                for (int z = b[1]; z <= b[3]; z++) {
                    if (++scanned > 8192) return false;                  // cost cap — assume clear if the box is huge
                    if (y < minYLevel.get()) continue;
                    BlockPos p = new BlockPos(x, y, z);
                    if (p.equals(feet) || p.equals(feet.down())) continue;   // the floor under the bot
                    var st = mc.world.getBlockState(p);
                    if (st.isAir() || st.isReplaceable() || st.getBlock() == Blocks.BEDROCK) continue;
                    return true;
                }
            }
        }
        return false;
    }

    private void afterSubBox(boolean stalled) {
        if (subBoxIdx + 1 < subBoxes.size()) {
            subBoxIdx++;
            subBoxRetries = 0;            // fresh budget for the next sub-box
            issueSubBox();
            timer = nextDelay();
        } else {
            afterChunk(stalled);
        }
    }

    // ----- COLLECT: vacuum the just-cleared sub-box's drops before moving on -----

    /**
     * A sub-box just cleared. If drop-collection is on and there's a kept item lying in it (and room to
     * hold more), enter the COLLECT state to walk over them; otherwise advance straight away. The
     * sub-box's XZ footprint is snapshotted so the bounds stay correct even though subBoxIdx hasn't moved.
     */
    private void beginCollect(boolean stalled) {
        if (!collectDrops.get() || !canHoldMoreTarget()) {
            afterSubBox(stalled);
            return;
        }
        int[] b = subBoxes.get(subBoxIdx);
        collectBounds = new int[]{b[0], b[1], b[2], b[3]};
        collectStalled = stalled;
        collectTarget = null;
        collectPathed = false;
        collectSettleTicks = 0;
        collectTargetTicks = 0;
        collectTotalTicks = 0;
        collectSkip.clear();
        if (nearestCollectable() == null) {
            afterSubBox(stalled);
            return;
        } // nothing dropped here
        baritone.getBuilderProcess().onLostControl();    // builder's done with this box; release it
        dbg("收集：正在吸取子区域 x[%d..%d] z[%d..%d] 内的掉落物", b[0], b[2], b[1], b[3]);
        go(State.COLLECT);
        timer = nextDelay();
    }

    private void tickCollect() {
        // No room to pick anything up -> stop; the next mining tick fires the storage cycle.
        if (!canHoldMoreTarget()) {
            dbg("收集：背包已满——结束");
            finishCollect();
            return;
        }
        // Overall cap: a few drops landed somewhere unreachable; don't linger forever.
        if (++collectTotalTicks > collectMaxSeconds.get() * 20) {
            dbg("收集：已达 %d 秒上限——继续前进", collectMaxSeconds.get());
            finishCollect();
            return;
        }
        // Working a live drop?
        if (collectTarget != null && collectTarget.isAlive() && !collectTarget.isRemoved()) {
            if (!collectPathed) {
                // Settle delay: let a freshly-dropped item come to rest before chasing it, so the bot
                // doesn't path to a stale block while it's still bouncing/rolling. Path once it's on the
                // ground (or the settle window elapses), reading its CURRENT block so we go to where it
                // actually landed.
                if (!collectTarget.isOnGround() && ++collectSettleTicks < COLLECT_SETTLE_TICKS) return;
                pathToBlock(collectTarget.getBlockPos()); // stand ON the drop (2b won't always grab from a block away)
                collectPathed = true;
                collectTargetTicks = 0;
                timer = nextDelay();
                return;
            }
            if (++collectTargetTicks > COLLECT_ITEM_TICKS) {
                dbg("收集：放弃掉落物 %d（无法到达）", collectTarget.getId());
                collectSkip.add(collectTarget.getId());
                collectTarget = null;                    // fall through and pick another
            } else {
                return;                                  // heading to it
            }
        } else {
            collectTarget = null;                        // picked up / despawned
        }
        // Pick the nearest remaining drop; the settle branch above paths to it on the next tick.
        ItemEntity next = nearestCollectable();
        if (next == null) {
            dbg("收集：所有掉落物已捡起");
            finishCollect();
            return;
        }
        collectTarget = next;
        collectPathed = false;
        collectSettleTicks = 0;
        collectTargetTicks = 0;
        timer = nextDelay();
    }

    /**
     * Nearest kept-item drop still on the ground in (or just around) the sub-box we're vacuuming.
     */
    private ItemEntity nearestCollectable() {
        if (collectBounds == null) return null;
        ItemEntity best = null;
        double bestSq = Double.MAX_VALUE;
        for (ItemEntity e : mc.world.getEntitiesByClass(ItemEntity.class, collectArea(),
            e -> e.isAlive() && !collectSkip.contains(e.getId()) && isTargetStack(e.getStack()))) {
            double d = e.squaredDistanceTo(mc.player);
            if (d < bestSq) {
                bestSq = d;
                best = e;
            }
        }
        return best;
    }

    /**
     * Nearest dropped item (matching p) within a few blocks of where we just broke it (it can bounce off).
     */
    private ItemEntity nearestDrop(BlockPos near, java.util.function.Predicate<ItemStack> p) {
        if (near == null || mc.world == null) return null;
        ItemEntity best = null;
        double bestSq = Double.MAX_VALUE;
        for (ItemEntity e : mc.world.getEntitiesByClass(ItemEntity.class, new Box(near).expand(4),
            e -> e.isAlive() && p.test(e.getStack()))) {
            double d = e.squaredDistanceTo(mc.player);
            if (d < bestSq) {
                bestSq = d;
                best = e;
            }
        }
        return best;
    }

    private enum Pickup {BUSY, DONE, GAVE_UP}

    /**
     * Reset the shared pickup tracker before a break, snapshotting how many matching items we hold.
     */
    private void beginPickup(java.util.function.Predicate<ItemStack> match) {
        pickupDrop = null;
        pickupPathed = false;
        pickupSettleTicks = 0;
        pickupGoal = null;
        pickupAttempts = 0;
        pickupBefore = countItemsMatching(match); // ITEM count, not slots — a recovered echest re-stacks
    }

    /**
     * Drive the shared shulker-drop pickup one tick. {@code breakPos} is where the shulker was broken,
     * {@code match} matches both the dropped item and the inventory stack. Returns DONE when the inventory
     * count rose (collected), GAVE_UP after ~10s (proceed anyway — the store will no-op if it's truly gone),
     * or BUSY while settling/chasing. Locates the actual drop and re-paths onto it as it drifts, so a
     * shulker that bounced a block off the break spot is still walked onto.
     */
    private Pickup tickPickupDrop(BlockPos breakPos, java.util.function.Predicate<ItemStack> match) {
        if (countItemsMatching(match) > pickupBefore) {
            if (baritone != null) baritone.getPathingBehavior().cancelEverything(); // stop the nudge walk
            pickupDrop = null;
            pickupGoal = null;
            return Pickup.DONE;
        }
        if (++pickupAttempts > 20 * 10) {
            if (baritone != null) baritone.getPathingBehavior().cancelEverything();
            pickupDrop = null;
            pickupGoal = null;
            return Pickup.GAVE_UP;
        }
        // (Re)acquire the dropped shulker item — it can pop a block off the break spot.
        if (pickupDrop == null || !pickupDrop.isAlive() || pickupDrop.isRemoved()) {
            pickupDrop = nearestDrop(breakPos, match);
            pickupPathed = false;
            pickupSettleTicks = 0;
            pickupGoal = null;
        }
        if (pickupDrop != null) {
            // Settle delay: let the freshly-broken shulker land before chasing, so we path to where it
            // actually lands (it may bounce a block over) instead of a stale spot.
            if (!pickupDrop.isOnGround() && ++pickupSettleTicks < COLLECT_SETTLE_TICKS) return Pickup.BUSY;
            // Re-path whenever the drop has drifted to a new block, so a bounce a block away is chased.
            BlockPos cur = pickupDrop.getBlockPos();
            if (!pickupPathed || !cur.equals(pickupGoal)) {
                pathToBlock(cur);              // stand ON the drop (2b won't always grab it from a block away)
                pickupGoal = cur;
                pickupPathed = true;
            }
        } else if (!pickupPathed && breakPos != null) {
            pathToBlock(breakPos);
            pickupPathed = true; // no entity in range yet — walk to the break spot
        }
        return Pickup.BUSY;
    }

    private boolean isEnderChest(ItemStack s) {
        return s.getItem() == Items.ENDER_CHEST;
    }

    /**
     * Shared "break the placed ender chest, then collect its drop" step, used by every echest-break site
     * (storage recover, deposit extract/stock, restock recover). On 2b a broken block can fly up to ~2
     * blocks, lag delays settling, and ghost blocks happen — so this breaks the chest (with a ghost-block
     * cap so a stale client block can't spin forever), then chases the dropped ender chest onto the bot
     * before reporting done. Returns {@code false} while still breaking/chasing (the caller should return
     * and tick again — timing is handled here), {@code true} once collected (or the ~10s give-up elapsed).
     * Clears {@code placedEchest} on completion.
     */
    private boolean breakAndCollectEchest() {
        if (placedEchest != null && mc.world.getBlockState(placedEchest).getBlock() == Blocks.ENDER_CHEST) {
            if (!pickupSnapshotTaken) {
                beginPickup(this::isEnderChest);
                pickupSnapshotTaken = true;
                pickupBreakTicks = 0;
            }
            if (++pickupBreakTicks <= 20 * 10) {                 // still swinging (cap ~10s for ghost blocks)
                BlockUtils.breakBlock(placedEchest, true);       // continuous until it pops — runs every tick
                return false;
            }
            dbg("破坏末影箱：10 秒后台块仍显示为末影箱——视为幽灵方块，转入拾取");
        }
        if (pickupSnapshotTaken) { // we placed/broke a chest this visit — chase the drop before proceeding
            Pickup r = tickPickupDrop(placedEchest, this::isEnderChest);
            if (r == Pickup.BUSY) {
                timer = nextDelay();
                return false;
            }
            if (r == Pickup.GAVE_UP) dbg("末影箱拾取：放弃追逐末影箱掉落物——继续执行");
            pickupSnapshotTaken = false;
        }
        placedEchest = null;
        return true;
    }

    /**
     * The sub-box XZ footprint (with a small margin) over the active Y band — where drops can rest.
     */
    private Box collectArea() {
        int yLo = (areaLimited ? curLayerBottomY() : minYLevel.get()) - 2;
        int yHi = (areaLimited ? curLayerTopY : quarryTopY) + 2;
        return new Box(collectBounds[0] - 2, yLo, collectBounds[1] - 2,
            collectBounds[2] + 3, yHi, collectBounds[3] + 3);
    }

    /**
     * Done vacuuming this sub-box: drop the walk goal and advance the quarry.
     */
    private void finishCollect() {
        baritone.getCustomGoalProcess().onLostControl();  // stop walking to drops
        collectTarget = null;
        collectBounds = null;
        go(State.MINING);                                 // afterSubBox issues the next box; MINING drives it
        afterSubBox(collectStalled);
    }

    /**
     * The current chunk box is finished (cleared) or abandoned (stalled). For a bounded area, count it
     * toward the CURRENT LAYER; once every chunk in the layer is done, drop one layer and re-sweep the
     * whole area (or finish the run once we've cleared down to areaMinY). For the infinite spiral it just
     * advances to the next chunk (full-height). Returns true if it routed to area-complete.
     */
    private boolean afterChunk(boolean stalled) {
        if (debugLog.get()) {
            int[] c = countMineBlocksInChunk(curCX, curCZ);
            dbg("区块 [%d,%d] 完成（%s）：选区内剩余 %d 个目标方块，%d 个暴露在外",
                curCX, curCZ, stalled ? "卡住" : "已清空", c[0], c[1]);
        }
        if (areaLimited && ++areaChunksDone >= areaChunksTotal) {
            // Whole-area horizontal layer cleared. Drop to the next layer and re-sweep, or — once the
            // next layer would start below the area floor — the area is fully mined.
            if (curLayerBottomY() <= areaMinY) {
                onAreaComplete();
                return true;
            }
            curLayerTopY -= layerThickness();
            resetSpiralStepper();                              // re-sweep every chunk at the new, lower layer
            info("当前层已清空——下降到 y[%d..%d] 并重新横扫整个区域。", curLayerBottomY(), curLayerTopY);
            startClearArea();
            timer = nextDelay();
            return false;
        }
        advanceSpiral();
        info(stalled ? "已跳过区块——前往区块 [%d, %d]。" : "区块已清空——前往区块 [%d, %d]。", curCX, curCZ);
        startClearArea();
        timer = nextDelay();
        return false;
    }

    /**
     * Every in-box chunk has been cleared/skipped: store any remaining yield, then finish the run.
     */
    private void onAreaComplete() {
        areaComplete = true;
        stopMining();
        dbg("自定义区域已完全清空（%d 个区块）", areaChunksTotal);
        if (hasTargetStacks() && countItem(Items.ENDER_CHEST) > 0) {
            info("区域已清空——正在存储最后的收获。");
            go(State.CLEAR_AREA);             // final storage cycle; resumeMining() then routes to DONE
        } else {
            doneReason = "自定义区域已完全清空";
            go(State.DONE);
        }
    }

    private boolean chunkInGrid(int cx, int cz) {
        return cx >= gridCxMin && cx <= gridCxMax && cz >= gridCzMin && cz <= gridCzMax;
    }

    /**
     * Call IBuilderProcess.clearArea(BlockPos, BlockPos) reflectively. The addon is Yarn-mapped and
     * the Baritone API jar isn't, so we can't name its BlockPos parameter type at compile time — but
     * both BlockPos classes are identical at runtime after Fabric remapping, so reflection resolves
     * and invokes cleanly. (Same reason the addon drives MineProcess by name and pushes settings by
     * name.)
     */
    private void callClearArea(BlockPos c1, BlockPos c2) {
        try {
            Object builder = baritone.getBuilderProcess();
            builder.getClass().getMethod("clearArea", BlockPos.class, BlockPos.class).invoke(builder, c1, c2);
        } catch (Exception e) {
            warning("无法启动 clearArea——当前 Baritone 版本的 BuilderProcess 是否可用？");
            dbg("clearArea 反射调用失败：%s", e.toString());
        }
    }

    /**
     * Step the spiral one chunk outward; the next clearArea() box is built from curCX/curCZ. When the
     * area is bounded, keep stepping past any chunk outside the grid so only in-box chunks are mined
     * (a guard cap stops a runaway if the grid math is ever off). The caller only advances while
     * in-box chunks remain, so an in-grid chunk is always found.
     */
    private void advanceSpiral() {
        if (areaLimited) {
            int guard = 0;
            do {
                stepSpiral();
            } while (!chunkInGrid(startCX + spX, startCZ + spZ) && ++guard < 100000);
        } else {
            stepSpiral();
        }
        curCX = startCX + spX;
        curCZ = startCZ + spZ;
    }

    /**
     * Outward square spiral over chunk offsets: (0,0),(1,0),(1,1),(0,1),(-1,1),(-1,0),(-1,-1)…
     * Directions cycle +x,+z,-x,-z; the segment length grows by one every two direction changes.
     */
    private void stepSpiral() {
        switch (spDir) {
            case 0 -> spX++;
            case 1 -> spZ++;
            case 2 -> spX--;
            default -> spZ--;
        }
        if (--spSegLeft == 0) {
            spDir = (spDir + 1) & 3;
            if (++spSegDone == 2) {
                spSegDone = 0;
                spSegLen++;
            }
            spSegLeft = spSegLen;
        }
    }

    // ---------------- Inventory helpers ----------------

    /**
     * Empty slots in the MAIN inventory only (indices 9-35); the hotbar is reserved for staging.
     */
    private int emptyMainSlots() {
        int n = 0;
        for (int i = 9; i <= 35; i++) if (mc.player.getInventory().getStack(i).isEmpty()) n++;
        return n;
    }

    /**
     * Can the MAIN inventory (9-35) accept even one more target block? True if there's an empty slot
     * (room for a new stack) or a target stack below 64 (room to top it off). When this is false the
     * inventory is completely packed — every target stack is a full 64 and no empty slots remain — so
     * a storage cycle will fill shulkers with whole stacks (the 'require-full-stacks' trigger).
     * Reserved non-target items (echest/shulker/tool/food) occupying a slot simply don't add capacity.
     */
    private boolean canHoldMoreTarget() {
        var inv = mc.player.getInventory();
        for (int i = 9; i <= 35; i++) {
            ItemStack s = inv.getStack(i);
            if (s.isEmpty()) return true;
            if (isTargetStack(s) && s.getCount() < s.getMaxCount()) return true;
        }
        return false;
    }

    private boolean hasTargetStacks() {
        for (int i = 0; i < 36; i++) if (isTargetStack(mc.player.getInventory().getStack(i))) return true;
        return false;
    }

    /**
     * True if MORE THAN ONE hotbar slot (0-8) holds a target stack. One group is the intentionally
     * retained scaffold block (see sweepHotbarTargets()); only additional groups beyond it are
     * genuine overflow that couldn't be relocated because the main inventory is full. Feeds the
     * storage overflow guard in tickMining().
     */
    private boolean hotbarHasTarget() {
        var inv = mc.player.getInventory();
        int groups = 0;
        for (int i = 0; i <= 8; i++) if (isTargetStack(inv.getStack(i))) groups++;
        return groups > 1; // 一组是保留的垫脚方块，超过一组才是真正的溢出
    }

    /**
     * A "target" for inventory purposes = a kept item (the mined DROP), not the world block mined.
     */
    private boolean isTargetStack(ItemStack stack) {
        if (stack.isEmpty()) return false;
        return keepItems.get().contains(stack.getItem());
    }

    private int countItem(Item item) {
        int n = 0;
        for (int i = 0; i < 36; i++) if (mc.player.getInventory().getStack(i).getItem() == item) n++;
        return n;
    }

    private boolean isEmptyShulkerStack(ItemStack stack) {
        return isShulker(stack) && !hasContents(stack);
    }

    private boolean isFilledShulkerStack(ItemStack stack) {
        return isShulker(stack) && hasContents(stack);
    }

    private boolean isShulker(ItemStack stack) {
        return !stack.isEmpty()
            && stack.getItem() instanceof BlockItem bi
            && bi.getBlock() instanceof ShulkerBoxBlock;
    }

    /**
     * Container-contents detection for a shulker item in 1.21.4 uses the CONTAINER component.
     */
    private boolean hasContents(ItemStack stack) {
        var c = stack.get(DataComponentTypes.CONTAINER);
        return c != null && c.stream().findAny().isPresent();
    }

    private int countShulkers(java.util.function.Predicate<ItemStack> p) {
        int n = 0;
        for (int i = 0; i < 36; i++) if (p.test(mc.player.getInventory().getStack(i))) n++;
        return n;
    }

    /**
     * Total ITEM COUNT (summed stack sizes), not slot count, of inventory stacks matching p. The shared
     * pickup success check must use this: a recovered ender chest re-stacks into an existing echest slot,
     * so the slot count (countShulkers) wouldn't change and the pickup would never register as done. (For
     * non-stackable drops like filled/tool shulkers this equals the slot count, so it's safe everywhere.)
     */
    private int countItemsMatching(java.util.function.Predicate<ItemStack> p) {
        int n = 0;
        for (int i = 0; i < 36; i++) {
            ItemStack s = mc.player.getInventory().getStack(i);
            if (p.test(s)) n += s.getCount();
        }
        return n;
    }

    private boolean isEmptyShulkerInInv(ItemStack s) {
        return isEmptyShulkerStack(s);
    }

    private boolean isFilledShulkerInInv(ItemStack s) {
        return isFilledShulkerStack(s);
    }

    private boolean isEmptyShulker(ItemStack s) {
        return isEmptyShulkerStack(s);
    }

    /**
     * A FILLED loot shulker (has contents) that is NOT the tool-shulker — i.e. mined haul to haul off.
     */
    private boolean isLootFilledShulker(ItemStack s) {
        return isFilledShulkerStack(s) && !isToolBearingShulker(s);
    }

    /**
     * "Risky" foods we throw out rather than keep for AutoEat: ones that apply a harmful effect or
     * teleport the bot out of position. Stews are caught separately by the non-stackable check in
     * {@link #isRiskyFood} (and listed here too for clarity).
     */
    private static final java.util.Set<Item> RISKY_FOODS = java.util.Set.of(
        Items.ROTTEN_FLESH, Items.SPIDER_EYE, Items.POISONOUS_POTATO, Items.PUFFERFISH,
        Items.CHICKEN, Items.CHORUS_FRUIT,
        Items.SUSPICIOUS_STEW, Items.MUSHROOM_STEW, Items.RABBIT_STEW, Items.BEETROOT_SOUP
    );

    /**
     * A food we'd rather drop than keep: an explicitly-listed harmful/teleport food (rotten flesh,
     * spider eye, poisonous/raw foods, pufferfish, chorus fruit), or ANY non-stackable food — which
     * in vanilla is exactly the stews (mushroom/rabbit/beetroot/suspicious), so modded or future
     * specialty foods are covered too. Normal stackable foods (bread, cooked meat, carrots, golden
     * apples, …) are not risky and are kept for AutoEat.
     */
    private boolean isRiskyFood(ItemStack s) {
        if (RISKY_FOODS.contains(s.getItem())) return true;
        return s.contains(DataComponentTypes.FOOD) && s.getMaxCount() == 1; // stews / specialty foods
    }

    /**
     * Drop the first junk slot found (one per call). Returns true if something was dropped.
     */
    private boolean dropOneJunk() {
        for (int i = 0; i < 36; i++) {
            ItemStack s = mc.player.getInventory().getStack(i);
            if (s.isEmpty()) continue;
            if (isTargetStack(s)) continue;
            if (keepInventoryItems.get().contains(s.getItem())) continue;
            if (isShulker(s)) continue;
            if (s.getItem() == Items.ENDER_CHEST) continue;
            if (s.contains(DataComponentTypes.TOOL)) continue;
            // Keep good food for AutoEat, but let risky foods (rotten flesh, stews, poison/teleport
            // foods) fall through to be dropped when 'drop-bad-food' is on.
            if (s.contains(DataComponentTypes.FOOD) && !(dropBadFood.get() && isRiskyFood(s))) continue;
            InvUtils.drop().slot(i);
            return true;
        }
        return false;
    }

    // ---------------- Tool restock ----------------

    /**
     * Top up every tool type we keep stocked from the OPEN ender chest: the main restock-tool, plus a
     * shovel when 'also-restock-shovel' is on. Best-effort — a missing secondary tool only logs, it never
     * pauses the run (the dedicated tool-shulker cycle still guards the PRIMARY tool).
     */
    private void restockTool(ScreenHandler h) {
        boolean primary = true;
        for (ToolType t : restockToolTypes()) {
            restockOneTool(h, t, primary);
            primary = false;
        }
    }

    /**
     * Pull one fresh tool of type {@code t} from the open chest if we don't already hold a fresh one.
     */
    private void restockOneTool(ScreenHandler h, ToolType t, boolean primary) {
        if (hasFreshTool(t)) return;             // a fresh spare is already in reach — AutoTool will swap to it
        dbg("补充检查：手上没有完好的%s -> 去末影箱里找", t);
        // Match the tool type specifically (by item type, so custom names/enchants don't matter) — a
        // named axe/sword in the chest can't be grabbed by mistake.
        int slot = findContainerSlot(h, s ->
            isToolOfType(s, t)
                && (s.getMaxDamage() - s.getDamage()) >= restockDurability.get()
                && (!reserveSilk.get() || !Utils.hasEnchantments(s, Enchantments.SILK_TOUCH)));
        if (slot >= 0) {
            int free = freeHotbarSlot();
            if (free != -1) swapToHotbar(h, slot, free); // into the hotbar so AutoTool/mining can use it
            else quickMove(h, slot);                     // fallback
            dbg("已将%s补充到快捷栏槽位 %d", t, free);
            info("已补充%s。", toolName(t));
        } else if (primary) {
            dbg("末影箱里没有完好的%s", t);
            warning("末影箱里没有完好的%s。", toolName(t));
        } else {
            dbg("末影箱里没有完好的%s（次要工具）——跳过，继续挖掘", t);
        }
    }

    /**
     * 工具类型的中文显示名（用于聊天消息）。
     */
    private static String toolName(ToolType t) {
        return switch (t) {
            case Pickaxe -> "镐子";
            case Shovel -> "铲子";
            case Axe -> "斧头";
            case Hoe -> "锄头";
            case Auto -> "自动工具";
        };
    }

    /**
     * Tool types kept stocked from the ender chest: the main restock-tool, plus a shovel if 'also-restock-shovel' is on (deduped).
     */
    private List<ToolType> restockToolTypes() {
        ToolType primary = toolType.get() == ToolType.Auto ? autoToolType() : toolType.get();
        List<ToolType> out = new java.util.ArrayList<>(2);
        out.add(primary);
        if (alsoRestockShovel.get() && primary != ToolType.Shovel) out.add(ToolType.Shovel);
        return out;
    }

    /**
     * True if the inventory already holds a fresh (durable, type-matched) tool of this type.
     */
    private boolean hasFreshTool(ToolType t) {
        for (int i = 0; i < 36; i++) if (isFreshTool(mc.player.getInventory().getStack(i), t)) return true;
        return false;
    }

    /**
     * True if the stack is a tool of the given type, regardless of custom name or enchants.
     */
    private boolean isToolOfType(ItemStack s, ToolType t) {
        Item i = s.getItem();
        return switch (t) {
            case Pickaxe -> i == Items.WOODEN_PICKAXE || i == Items.STONE_PICKAXE || i == Items.IRON_PICKAXE
                || i == Items.GOLDEN_PICKAXE || i == Items.DIAMOND_PICKAXE || i == Items.NETHERITE_PICKAXE;
            case Shovel -> i == Items.WOODEN_SHOVEL || i == Items.STONE_SHOVEL || i == Items.IRON_SHOVEL
                || i == Items.GOLDEN_SHOVEL || i == Items.DIAMOND_SHOVEL || i == Items.NETHERITE_SHOVEL;
            case Axe -> i == Items.WOODEN_AXE || i == Items.STONE_AXE || i == Items.IRON_AXE
                || i == Items.GOLDEN_AXE || i == Items.DIAMOND_AXE || i == Items.NETHERITE_AXE;
            case Hoe -> i == Items.WOODEN_HOE || i == Items.STONE_HOE || i == Items.IRON_HOE
                || i == Items.GOLDEN_HOE || i == Items.DIAMOND_HOE || i == Items.NETHERITE_HOE;
            case Auto -> isToolOfType(s, autoToolType());
        };
    }

    /**
     * Pick the tool type matching the mined blocks' mineable tag (sand→shovel, deepslate→pickaxe …).
     */
    private ToolType autoToolType() {
        for (Block b : mineBlocks.get()) {
            var st = b.getDefaultState();
            if (st.isIn(BlockTags.SHOVEL_MINEABLE)) return ToolType.Shovel;
            if (st.isIn(BlockTags.AXE_MINEABLE)) return ToolType.Axe;
            if (st.isIn(BlockTags.HOE_MINEABLE)) return ToolType.Hoe;
            if (st.isIn(BlockTags.PICKAXE_MINEABLE)) return ToolType.Pickaxe;
        }
        return ToolType.Pickaxe;
    }

    // ---------------- Tool-shulker restock cycle ----------------
    // A self-contained mini state-machine (entered as State.RESTOCK after CLEAR_AREA opens a pocket)
    // that cracks a TOOL-SHULKER stored in the ender chest to refill a fresh tool, then puts the
    // shulker back. Every world/container action is on its own tick + action-delay, exactly like the
    // storage cycle, so it never bursts packets. Because we match the tool-shulker by its CONTENTS
    // (a shulker holding a fresh tool of the chosen type), loot shulkers are never touched and the
    // tool-shulker needs no special colour or name. Aborts (no tool-shulker found, etc.) still recover
    // the placed ender chest before pausing, so nothing is left in the world.

    /**
     * Advance to a restock sub-phase, resetting the shared step/attempts counters.
     */
    private void setRestockPhase(RestockPhase p) {
        if (p != restockPhase) dbg("补充阶段 %s -> %s", restockPhase, p);
        restockPhase = p;
        step = 0;
        attempts = 0;
    }

    private void tickRestock() {
        final ToolType t = toolType.get() == ToolType.Auto ? autoToolType() : toolType.get();
        switch (restockPhase) {
            case PLACE_ECHEST -> {
                switch (tickPlace(s -> s.getItem() == Items.ENDER_CHEST)) {
                    case DONE -> {
                        placedEchest = pendingPlace;
                        dbg("补充：已放置末影箱于 %s", placedEchest.toShortString());
                        setRestockPhase(RestockPhase.OPEN_ECHEST);
                        timer = nextDelay();
                    }
                    case FAILED -> pause("补充工具：无法放置末影箱。");
                    case BUSY -> {
                    }
                }
            }
            case OPEN_ECHEST -> {
                if (step == 0) {
                    openBlock(placedEchest);
                    step = 1;
                    timer = nextDelay();
                } else if (isContainerOpen()) {
                    setRestockPhase(RestockPhase.TAKE_SHULKER);
                    timer = nextDelay();
                } else if (++attempts >= 20) pause("补充工具：末影箱未能打开。");
                else timer = nextDelay();
            }
            case TAKE_SHULKER -> {
                if (!isContainerOpen()) {
                    pause("补充工具：末影箱意外关闭。");
                    return;
                }
                ScreenHandler h = mc.player.currentScreenHandler;
                int slot = findContainerSlot(h, this::isToolShulker);
                if (slot < 0) { // no tool-shulker in the chest — recover the chest, then pause
                    closeScreen();
                    restockAbort = "补充工具：末影箱里没有工具潜影盒（装着完好的" + toolName(t) + "）。";
                    setRestockPhase(RestockPhase.BREAK_ECHEST);
                    timer = nextDelay();
                    return;
                }
                int free = freeHotbarSlot();
                if (free != -1) swapToHotbar(h, slot, free);
                else quickMove(h, slot);
                dbg("补充：已将工具潜影盒移入快捷栏槽位 %d", free);
                setRestockPhase(RestockPhase.CLOSE_ECHEST);
                timer = nextDelay();
            }
            case CLOSE_ECHEST -> {
                closeScreen();
                setRestockPhase(RestockPhase.PLACE_SHULKER);
                timer = nextDelay();
            }
            case PLACE_SHULKER -> {
                switch (tickPlace(this::isToolShulker)) {
                    case DONE -> {
                        placedShulker = pendingPlace;
                        restockShulkersBefore = countShulkers(this::isToolBearingShulker); // placed one is out of inv now
                        dbg("补充：已放置工具潜影盒于 %s（背包中备用工具潜影盒：%d 个）", placedShulker.toShortString(), restockShulkersBefore);
                        setRestockPhase(RestockPhase.OPEN_SHULKER);
                        timer = nextDelay();
                    }
                    case FAILED -> pause("补充工具：无法放置工具潜影盒 —— " + placeFail + "。");
                    case BUSY -> {
                    }
                }
            }
            case OPEN_SHULKER -> {
                if (step == 0) {
                    openBlock(placedShulker);
                    step = 1;
                    timer = nextDelay();
                } else if (isContainerOpen()) {
                    setRestockPhase(RestockPhase.TAKE_TOOL);
                    timer = nextDelay();
                } else if (++attempts >= 20) pause("补充工具：工具潜影盒未能打开。");
                else timer = nextDelay();
            }
            case TAKE_TOOL -> {
                if (!isContainerOpen()) {
                    pause("补充工具：工具潜影盒意外关闭。");
                    return;
                }
                ScreenHandler h = mc.player.currentScreenHandler;
                int slot = findContainerSlot(h, s -> isFreshTool(s, t));
                restockTookFresh = slot >= 0;
                if (slot >= 0) {
                    int free = freeHotbarSlot();
                    if (free != -1) swapToHotbar(h, slot, free);
                    else quickMove(h, slot);
                    dbg("补充：已取出完好的%s放入快捷栏槽位 %d", t, free);
                    info("已从潜影盒补充%s。", toolName(t));
                } else {
                    dbg("补充：工具潜影盒里已没有完好的%s", t); // keep the worn one; still recover/return the shulker
                }
                setRestockPhase(RestockPhase.STOW_TOOL);
                timer = nextDelay();
            }
            case STOW_TOOL -> { // put the worn (not broken) tool(s) back into the shulker — only if we got a fresh one
                if (!isContainerOpen()) {
                    pause("补充工具：工具潜影盒意外关闭。");
                    return;
                }
                if (!restockTookFresh) {
                    setRestockPhase(RestockPhase.CLOSE_SHULKER);
                    timer = nextDelay();
                    return;
                }
                ScreenHandler h = mc.player.currentScreenHandler;
                int worn = findPlayerSlotInContainer(h, s -> isSpentTool(s, t));
                if (worn >= 0 && containerHasRoomFor(h, h.slots.get(worn).getStack())) {
                    quickMove(h, worn);                 // one worn tool into the shulker, then loop
                    dbg("补充：已将磨损的%s放回工具潜影盒", t);
                    timer = fillMoveDelay();
                    return;
                }
                setRestockPhase(RestockPhase.CLOSE_SHULKER); // no more worn tools (or shulker full)
                timer = nextDelay();
            }
            case CLOSE_SHULKER -> {
                closeScreen();
                setRestockPhase(RestockPhase.BREAK_SHULKER);
                timer = nextDelay();
            }
            case BREAK_SHULKER -> {
                if (placedShulker != null && mc.world.getBlockState(placedShulker).getBlock() instanceof ShulkerBoxBlock) {
                    if (!pickupSnapshotTaken) {
                        beginPickup(this::isToolBearingShulker);
                        pickupSnapshotTaken = true;
                    } // snapshot BEFORE it pops
                    BlockUtils.breakBlock(placedShulker, true); // continuous until it pops (drops with its remaining + stowed tools)
                    return; // breaking must run every tick — no action-delay here
                }
                pickupSnapshotTaken = false;                  // chase the drop before reopening
                setRestockPhase(RestockPhase.PICKUP_SHULKER);
                timer = nextDelay();
            }
            case PICKUP_SHULKER -> { // make sure the broken tool-shulker is back in the inventory before reopening
                switch (tickPickupDrop(placedShulker, this::isToolBearingShulker)) {
                    case BUSY -> {
                    }
                    case GAVE_UP -> {
                        dbg("补充：放弃等待工具潜影盒掉落物——继续执行");
                        placedShulker = null;
                        setRestockPhase(RestockPhase.REOPEN_ECHEST);
                    }
                    case DONE -> {
                        placedShulker = null;
                        setRestockPhase(RestockPhase.REOPEN_ECHEST);
                    }
                }
                timer = nextDelay();
            }
            case REOPEN_ECHEST -> {
                if (step == 0) {
                    openBlock(placedEchest);
                    step = 1;
                    timer = nextDelay();
                } else if (isContainerOpen()) {
                    setRestockPhase(RestockPhase.RETURN_SHULKER);
                    timer = nextDelay();
                } else if (++attempts >= 20) pause("补充工具：末影箱未能重新打开。");
                else timer = nextDelay();
            }
            case RETURN_SHULKER -> {
                if (!isContainerOpen()) {
                    pause("补充工具：末影箱意外关闭。");
                    return;
                }
                ScreenHandler h = mc.player.currentScreenHandler;
                // step 1: waiting to confirm the last shift-click actually landed the shulker in the chest.
                if (step == 1) {
                    if (countContainerMatches(h, this::isToolBearingShulker) > restockReturnedBefore) {
                        step = 0;
                        attempts = 0;            // confirmed stored — look for another (or finish)
                    } else if (++attempts > 20 * 3) {
                        dbg("补充：工具潜影盒 3 秒后仍未确认入库——重试"); // re-issue below
                        step = 0;
                        attempts = 0;
                    } else {
                        timer = nextDelay();
                        return;
                    }
                }
                int playerSlot = findPlayerSlotInContainer(h, this::isToolBearingShulker);
                if (playerSlot >= 0 && containerHasRoomFor(h, h.slots.get(playerSlot).getStack())) {
                    restockReturnedBefore = countContainerMatches(h, this::isToolBearingShulker);
                    quickMove(h, playerSlot);
                    step = 1;                              // confirm it lands before recovering the echest
                    timer = fillMoveDelay();
                    return;
                }
                setRestockPhase(RestockPhase.CLOSE_ECHEST2);
                timer = nextDelay();
            }
            case CLOSE_ECHEST2 -> {
                closeScreen();
                setRestockPhase(RestockPhase.BREAK_ECHEST);
                timer = nextDelay();
            }
            case BREAK_ECHEST -> {
                if (!breakAndCollectEchest()) return; // break + chase the ender chest drop before finishing
                setRestockPhase(RestockPhase.DONE);
                timer = nextDelay();
            }
            default -> { // DONE
                restocking = false;
                if (restockAbort != null) {
                    String m = restockAbort;
                    restockAbort = null;
                    pause(m);
                } else {
                    dbg("补充循环完成——继续挖掘");
                    resumeMining();
                }
            }
        }
    }

    // ---------------- Food-shulker restock cycle ----------------
    // A self-contained mini state-machine (entered as State.FOOD_RESTOCK after CLEAR_AREA opens a pocket)
    // that cracks a FOOD-SHULKER stored in the ender chest to refill food, then puts the shulker back. It
    // mirrors the tool-shulker cycle exactly — every world/container action on its own tick + action-delay,
    // and the break/pickup uses the shared settle → chase → confirm tracker — so it never bursts packets and
    // a lag spike can't lose the shulker. The food-shulker is matched by its CONTENTS (a shulker holding
    // edible, non-risky food), so loot shulkers are never touched and it needs no special colour/name. It is
    // best-effort: a missing food-shulker (or one out of food) warns + latches rather than pausing, so a low
    // food supply never stalls an AFK run (running low on food, unlike a broken tool, isn't fatal to mining).

    /**
     * Advance to a food sub-phase, resetting the shared step/attempts counters.
     */
    private void setFoodPhase(FoodPhase p) {
        if (p != foodPhase) dbg("食物阶段 %s -> %s", foodPhase, p);
        foodPhase = p;
        step = 0;
        attempts = 0;
    }

    private void tickFoodRestock() {
        switch (foodPhase) {
            case PLACE_ECHEST -> {
                switch (tickPlace(s -> s.getItem() == Items.ENDER_CHEST)) {
                    case DONE -> {
                        placedEchest = pendingPlace;
                        dbg("食物：已放置末影箱于 %s", placedEchest.toShortString());
                        setFoodPhase(FoodPhase.OPEN_ECHEST);
                        timer = nextDelay();
                    }
                    case FAILED -> pause("补充食物：无法放置末影箱。");
                    case BUSY -> {
                    }
                }
            }
            case OPEN_ECHEST -> {
                if (step == 0) {
                    openBlock(placedEchest);
                    step = 1;
                    timer = nextDelay();
                } else if (isContainerOpen()) {
                    setFoodPhase(FoodPhase.TAKE_SHULKER);
                    timer = nextDelay();
                } else if (++attempts >= 20) pause("补充食物：末影箱未能打开。");
                else timer = nextDelay();
            }
            case TAKE_SHULKER -> {
                if (!isContainerOpen()) {
                    pause("补充食物：末影箱意外关闭。");
                    return;
                }
                ScreenHandler h = mc.player.currentScreenHandler;
                int slot = findContainerSlot(h, this::isFoodShulker);
                if (slot < 0) { // no food-shulker in the chest — recover the chest, then warn + latch (best-effort)
                    closeScreen();
                    foodRestockAbort = "补充食物：末影箱里没有食物潜影盒（装着可食用食物）——不补充继续挖掘。";
                    setFoodPhase(FoodPhase.BREAK_ECHEST);
                    timer = nextDelay();
                    return;
                }
                int free = freeHotbarSlot();
                if (free != -1) swapToHotbar(h, slot, free);
                else quickMove(h, slot);
                dbg("食物：已将食物潜影盒移入快捷栏槽位 %d", free);
                setFoodPhase(FoodPhase.CLOSE_ECHEST);
                timer = nextDelay();
            }
            case CLOSE_ECHEST -> {
                closeScreen();
                setFoodPhase(FoodPhase.PLACE_SHULKER);
                timer = nextDelay();
            }
            case PLACE_SHULKER -> {
                switch (tickPlace(this::isFoodShulker)) {
                    case DONE -> {
                        placedShulker = pendingPlace;
                        dbg("食物：已放置食物潜影盒于 %s", placedShulker.toShortString());
                        setFoodPhase(FoodPhase.OPEN_SHULKER);
                        timer = nextDelay();
                    }
                    case FAILED -> pause("补充食物：无法放置食物潜影盒 —— " + placeFail + "。");
                    case BUSY -> {
                    }
                }
            }
            case OPEN_SHULKER -> {
                if (step == 0) {
                    openBlock(placedShulker);
                    step = 1;
                    timer = nextDelay();
                } else if (isContainerOpen()) {
                    setFoodPhase(FoodPhase.TAKE_FOOD);
                    timer = nextDelay();
                } else if (++attempts >= 20) pause("补充食物：食物潜影盒未能打开。");
                else timer = nextDelay();
            }
            case TAKE_FOOD -> { // pull good food by preference, one stack per tick, up to the restock count
                if (!isContainerOpen()) {
                    pause("补充食物：食物潜影盒意外关闭。");
                    return;
                }
                ScreenHandler h = mc.player.currentScreenHandler;
                int target = Math.max(foodRestockCount.get(), minFoodOnHand.get());
                if (countGoodFood() >= target) {
                    setFoodPhase(FoodPhase.CLOSE_SHULKER);
                    timer = nextDelay();
                    return;
                }
                int slot = findBestFoodContainerSlot(h);
                if (slot < 0) {                      // shulker has no (more) good food
                    foodShulkerEmptied = true;       // it's now empty of food — keep it recognisable for pickup/return
                    setFoodPhase(FoodPhase.CLOSE_SHULKER);
                    timer = nextDelay();
                    return;
                }
                int free = freeHotbarSlot();
                if (countGoodFood() == 0 && free != -1)
                    swapToHotbar(h, slot, free); // first stack into the hotbar (for AutoEat)
                else quickMove(h, slot);                                             // the rest into the main inventory
                foodTookAny = true;
                timer = fillMoveDelay();
            }
            case CLOSE_SHULKER -> {
                closeScreen();
                setFoodPhase(FoodPhase.BREAK_SHULKER);
                timer = nextDelay();
            }
            case BREAK_SHULKER -> {
                if (placedShulker != null && mc.world.getBlockState(placedShulker).getBlock() instanceof ShulkerBoxBlock) {
                    if (!pickupSnapshotTaken) {
                        beginPickup(this::isReturnableFoodShulker);
                        pickupSnapshotTaken = true;
                    } // snapshot BEFORE it pops
                    BlockUtils.breakBlock(placedShulker, true); // continuous until it pops (drops with its remaining food)
                    return; // breaking must run every tick — no action-delay here
                }
                pickupSnapshotTaken = false;                  // chase the drop before reopening
                setFoodPhase(FoodPhase.PICKUP_SHULKER);
                timer = nextDelay();
            }
            case PICKUP_SHULKER -> { // make sure the broken food-shulker is back in the inventory before reopening
                switch (tickPickupDrop(placedShulker, this::isReturnableFoodShulker)) {
                    case BUSY -> {
                    }
                    case GAVE_UP -> {
                        dbg("食物：放弃等待食物潜影盒掉落物——继续执行");
                        placedShulker = null;
                        setFoodPhase(FoodPhase.REOPEN_ECHEST);
                    }
                    case DONE -> {
                        placedShulker = null;
                        setFoodPhase(FoodPhase.REOPEN_ECHEST);
                    }
                }
                timer = nextDelay();
            }
            case REOPEN_ECHEST -> {
                if (step == 0) {
                    openBlock(placedEchest);
                    foodReturnedBefore = -1;
                    step = 1;
                    timer = nextDelay();
                } else if (isContainerOpen()) {
                    setFoodPhase(FoodPhase.RETURN_SHULKER);
                    timer = nextDelay();
                } else if (++attempts >= 20) pause("补充食物：末影箱未能重新打开。");
                else timer = nextDelay();
            }
            case RETURN_SHULKER -> {
                if (!isContainerOpen()) {
                    pause("补充食物：末影箱意外关闭。");
                    return;
                }
                ScreenHandler h = mc.player.currentScreenHandler;
                // step 1: confirm the last shift-click actually landed the shulker in the chest before the next.
                if (step == 1) {
                    if (countContainerMatches(h, this::isReturnableFoodShulker) > foodReturnedBefore) {
                        step = 0;
                        attempts = 0;            // confirmed stored — look for another (or finish)
                    } else if (++attempts > 20 * 3) {
                        dbg("食物：食物潜影盒 3 秒后仍未确认入库——重试");
                        step = 0;
                        attempts = 0;
                    } else {
                        timer = nextDelay();
                        return;
                    }
                }
                int playerSlot = findPlayerSlotInContainer(h, this::isReturnableFoodShulker);
                if (playerSlot >= 0 && containerHasRoomFor(h, h.slots.get(playerSlot).getStack())) {
                    foodReturnedBefore = countContainerMatches(h, this::isReturnableFoodShulker);
                    quickMove(h, playerSlot);
                    step = 1;                              // confirm it lands before recovering the echest
                    timer = fillMoveDelay();
                    return;
                }
                setFoodPhase(FoodPhase.CLOSE_ECHEST2);
                timer = nextDelay();
            }
            case CLOSE_ECHEST2 -> {
                closeScreen();
                setFoodPhase(FoodPhase.BREAK_ECHEST);
                timer = nextDelay();
            }
            case BREAK_ECHEST -> {
                if (!breakAndCollectEchest()) return; // break + chase the ender chest drop before finishing
                setFoodPhase(FoodPhase.DONE);
                timer = nextDelay();
            }
            default -> { // DONE
                foodRestocking = false;
                if (!foodTookAny) { // found no food-shulker, or it held no edible food — warn once and latch
                    foodRestockExhausted = true;
                    warning(foodRestockAbort != null ? foodRestockAbort
                        : "补给食物：那个装食物的潜影盒里已无任何可食用之物——只能在不补充补给的情况下继续挖掘。");
                    foodRestockAbort = null;
                } else {
                    dbg("食物补充完成（手头有 %d 个优质食物）——继续挖掘", countGoodFood());
                    info("已补充食物。");
                }
                resumeMining();
            }
        }
    }

    // ---- Food detection + preference ----

    /**
     * High-saturation processed/cooked staples — preference tier 4 (above natural/uncooked food).
     */
    private static final java.util.Set<Item> COOKED_FOODS = java.util.Set.of(
        Items.COOKED_BEEF, Items.COOKED_PORKCHOP, Items.COOKED_CHICKEN, Items.COOKED_MUTTON,
        Items.COOKED_RABBIT, Items.COOKED_COD, Items.COOKED_SALMON,
        Items.BREAD, Items.BAKED_POTATO, Items.PUMPKIN_PIE, Items.DRIED_KELP
    );

    /**
     * An edible food we're happy to keep/eat: has the FOOD component and isn't a risky (harmful/teleport/stew) food.
     */
    private boolean isGoodFood(ItemStack s) {
        return !s.isEmpty() && s.contains(DataComponentTypes.FOOD) && !isRiskyFood(s);
    }

    /**
     * Total good-food ITEM count (summed stack sizes) in the inventory — the food-restock trigger/target metric.
     */
    private int countGoodFood() {
        return countItemsMatching(this::isGoodFood);
    }

    /**
     * Preference rank for restocking food (lower = grabbed first): golden carrot (1), enchanted golden
     * apple (2), golden apple (3), cooked meats / bread / other processed staples (4), then any other
     * edible food — natural/uncooked like apples and carrots (5).
     */
    private int foodPriority(Item i) {
        if (i == Items.GOLDEN_CARROT) return 1;
        if (i == Items.ENCHANTED_GOLDEN_APPLE) return 2;
        if (i == Items.GOLDEN_APPLE) return 3;
        if (COOKED_FOODS.contains(i)) return 4;
        return 5;
    }

    /**
     * Container-half slot of the highest-preference good food in the open shulker, or -1 if it holds none.
     */
    private int findBestFoodContainerSlot(ScreenHandler h) {
        int containerSlots = h.slots.size() - 36;
        int best = -1, bestPriority = Integer.MAX_VALUE;
        for (int i = 0; i < containerSlots; i++) {
            ItemStack s = h.slots.get(i).getStack();
            if (!isGoodFood(s)) continue;
            int p = foodPriority(s.getItem());
            if (p < bestPriority) {
                bestPriority = p;
                best = i;
            }
        }
        return best;
    }

    /**
     * A shulker that holds at least one good (edible, non-risky) food — the food-shulker the cycle cracks.
     */
    private boolean isFoodShulker(ItemStack s) {
        if (!isShulker(s)) return false;
        var c = s.get(DataComponentTypes.CONTAINER);
        if (c == null) return false;
        return c.stream().anyMatch(this::isGoodFood);
    }

    /**
     * The shulker to chase/return after the food cycle: the food-shulker (still holding food), or — once
     * we've emptied it of food this cycle — the now-empty shulker. Only matching the empty case while
     * {@code foodShulkerEmptied} is set keeps a spare empty shulker from being mistaken for it on a normal
     * (food still inside) refill; on the rare emptied refill a stray empty simply rides back into the
     * echest buffer too, which is harmless (empties belong in the echest anyway).
     */
    private boolean isReturnableFoodShulker(ItemStack s) {
        return isFoodShulker(s) || (foodShulkerEmptied && isEmptyShulkerStack(s));
    }

    /**
     * True when there is NO fresh tool of the restock type anywhere in the inventory — time to restock.
     */
    private boolean toolNeedsRestock() {
        final ToolType t = toolType.get() == ToolType.Auto ? autoToolType() : toolType.get();
        for (int i = 0; i < 36; i++) {
            if (isFreshTool(mc.player.getInventory().getStack(i), t)) return false;
        }
        return true;
    }

    /**
     * A usable spare: right tool type, durability at/above the threshold, and (optionally) not Silk Touch.
     */
    private boolean isFreshTool(ItemStack s, ToolType t) {
        if (s.isEmpty() || !isToolOfType(s, t)) return false;
        if ((s.getMaxDamage() - s.getDamage()) < restockDurability.get()) return false;
        return !reserveSilk.get() || !Utils.hasEnchantments(s, Enchantments.SILK_TOUCH);
    }

    /**
     * A SPENT tool worth stowing back in the shulker: right type, worn below the restock threshold but NOT
     * broken, and never the reserved Silk Touch tool (which stays in the inventory for ender chests).
     */
    private boolean isSpentTool(ItemStack s, ToolType t) {
        if (s.isEmpty() || !isToolOfType(s, t)) return false;
        if (reserveSilk.get() && Utils.hasEnchantments(s, Enchantments.SILK_TOUCH)) return false;
        int rem = s.getMaxDamage() - s.getDamage();
        return rem > 0 && rem < restockDurability.get();
    }

    /**
     * A shulker that holds at least one FRESH tool of the restock type (the one we pull a tool from).
     */
    private boolean isToolShulker(ItemStack s) {
        return shulkerHoldsTool(s, true);
    }

    /**
     * A shulker that holds any tool of the restock type, fresh or worn (the one we put back).
     */
    private boolean isToolBearingShulker(ItemStack s) {
        return shulkerHoldsTool(s, false);
    }

    private boolean shulkerHoldsTool(ItemStack s, boolean requireFresh) {
        if (!isShulker(s)) return false;
        var c = s.get(DataComponentTypes.CONTAINER);
        if (c == null) return false;
        final ToolType t = toolType.get() == ToolType.Auto ? autoToolType() : toolType.get();
        return c.stream().anyMatch(inner -> requireFresh ? isFreshTool(inner, t) : isToolOfType(inner, t));
    }

    // ---------------- Container interaction ----------------
    // Vanilla ScreenHandler + interactionManager APIs. Slot indexing: the player
    // inventory is always the trailing 36 slots of the open handler.

    private boolean isContainerOpen() {
        return mc.player != null
            && mc.player.currentScreenHandler != mc.player.playerScreenHandler;
    }

    private void openBlock(BlockPos pos) {
        if (pos == null) return;
        Vec3d hit = Vec3d.ofCenter(pos);
        Rotations.rotate(Rotations.getYaw(pos), Rotations.getPitch(pos), () -> {
            BlockHitResult bhr = new BlockHitResult(hit, Direction.UP, pos, false);
            BlockUtils.interact(bhr, Hand.MAIN_HAND, true);
        });
    }

    private void closeScreen() {
        if (isContainerOpen()) mc.player.closeHandledScreen();
    }

    /**
     * Find a container-half slot (the chest/shulker, not the player rows) matching p.
     */
    private int findContainerSlot(ScreenHandler h, java.util.function.Predicate<ItemStack> p) {
        int containerSlots = h.slots.size() - 36; // player inv is always the trailing 36 slots
        for (int i = 0; i < containerSlots; i++) {
            Slot slot = h.slots.get(i);
            if (p.test(slot.getStack())) return i;
        }
        return -1;
    }

    /**
     * Count stacks in the container half (the chest/shulker, not the player rows) matching p.
     */
    private int countContainerMatches(ScreenHandler h, java.util.function.Predicate<ItemStack> p) {
        int containerSlots = h.slots.size() - 36;
        int n = 0;
        for (int i = 0; i < containerSlots; i++) if (p.test(h.slots.get(i).getStack())) n++;
        return n;
    }

    /**
     * Count the empty slots in the container half (used to size a refill to the echest's free space).
     */
    private int echestFreeSlots(ScreenHandler h) {
        int containerSlots = h.slots.size() - 36;
        int free = 0;
        for (int i = 0; i < containerSlots; i++) if (h.slots.get(i).getStack().isEmpty()) free++;
        return free;
    }

    /**
     * True if the container half (the chest/shulker, not the player rows) can accept {@code s}:
     * either an empty slot, or — for stackable items — a non-full stack of the same item. Used to
     * make fills/stores destination-aware so a blind shift-click can't spin against a full
     * container, and so a filled shulker (non-stackable) only counts an empty slot as room.
     */
    private boolean containerHasRoomFor(ScreenHandler h, ItemStack s) {
        int containerSlots = h.slots.size() - 36;
        for (int i = 0; i < containerSlots; i++) {
            ItemStack c = h.slots.get(i).getStack();
            if (c.isEmpty()) return true;
            if (s.getMaxCount() > 1 && ItemStack.areItemsAndComponentsEqual(c, s) && c.getCount() < c.getMaxCount())
                return true;
        }
        return false;
    }

    /**
     * Find a player-half slot (within an open container) matching p.
     */
    private int findPlayerSlotInContainer(ScreenHandler h, java.util.function.Predicate<ItemStack> p) {
        int total = h.slots.size();
        for (int i = total - 36; i < total; i++) {
            Slot slot = h.slots.get(i);
            if (p.test(slot.getStack())) return i;
        }
        return -1;
    }

    /**
     * Shift-click a slot (moves the stack to the opposite inventory half).
     */
    private void quickMove(ScreenHandler h, int slotIndex) {
        mc.interactionManager.clickSlot(h.syncId, slotIndex, 0, SlotActionType.QUICK_MOVE, mc.player);
    }

    // ---------------- Placement + safety ----------------

    /**
     * Find an air block beside the bot to place storage in, that the game can actually place against.
     * Checks both feet and head level, preferring a spot sitting on a solid block (rests on the floor),
     * then falling back to any air spot with a solid orthogonal face to place against (a wall/floor side).
     * In the top-down thin-layer quarry the bot is often in a 2-tall slot, so head-level + side-face spots
     * matter. Skips anything in {@code avoid} (spots a place packet already failed on) and below the floor.
     */
    private BlockPos findPlacementSpot(java.util.Set<BlockPos> avoid) {
        BlockPos feet = mc.player.getBlockPos();
        // 1) preferred: air beside the bot (feet then head level) resting on a solid block
        for (int dy = 0; dy <= 1; dy++)
            for (Direction dir : HORIZONTAL) {
                BlockPos t = feet.up(dy).offset(dir);
                if (t.getY() < minYLevel.get() || avoid.contains(t)) continue;
                if (isAirAt(t) && isSolidAt(t.down())) return t;
            }
        // 2) fallback: air beside the bot with ANY solid orthogonal face to place against
        for (int dy = 0; dy <= 1; dy++)
            for (Direction dir : HORIZONTAL) {
                BlockPos t = feet.up(dy).offset(dir);
                if (t.getY() < minYLevel.get() || avoid.contains(t)) continue;
                if (isAirAt(t) && hasAnySolidFace(t, feet)) return t;
            }
        return null;
    }

    private boolean isAirAt(BlockPos p) {
        return mc.world.getBlockState(p).isReplaceable();
    }

    private boolean isSolidAt(BlockPos p) {
        return !mc.world.getBlockState(p).isReplaceable();
    }

    /**
     * True if {@code p} has a solid orthogonal neighbour to place against (excluding the bot's own body).
     */
    private boolean hasAnySolidFace(BlockPos p, BlockPos feet) {
        for (Direction d : Direction.values()) {
            BlockPos n = p.offset(d);
            if (n.equals(feet) || n.equals(feet.up())) continue; // the bot itself isn't a support
            if (isSolidAt(n)) return true;
        }
        return false;
    }

    /**
     * First empty hotbar slot (0-8), or -1 if the hotbar is full.
     */
    private int freeHotbarSlot() {
        for (int i = 0; i <= 8; i++) if (mc.player.getInventory().getStack(i).isEmpty()) return i;
        return -1;
    }

    /**
     * Move the item at a (currently-open) container slot into a hotbar slot — single SWAP packet.
     */
    private void swapToHotbar(ScreenHandler h, int fromSlot, int hotbarSlot) {
        mc.interactionManager.clickSlot(h.syncId, fromSlot, hotbarSlot, SlotActionType.SWAP, mc.player);
    }

    /**
     * Keep the hotbar nearly free of target blocks (BepHax-style hotbar cleaning), EXCEPT one stack
     * that is retained as scaffolding so Baritone always has blocks to place (parkour-place / pillar).
     * Vanilla item pickup fills empty hotbar slots before main-inventory slots, so mined blocks pile
     * into the hotbar and leave no room to stage the shulker/ender chest — the root cause of "a
     * shulker gets pulled but never placed". Shifts ONE excess target stack from the hotbar into the
     * main inventory (one QUICK_MOVE packet) per call. MUST only be called when no container is open
     * (it acts on the player's own screen handler), and only when the main inventory can actually
     * receive the stack, so it never spins with no progress. Returns true if it moved one.
     */
    private boolean sweepHotbarTargets() {
        var inv = mc.player.getInventory();
        boolean scaffoldKept = false;
        for (int i = 0; i <= 8; i++) {
            ItemStack s = inv.getStack(i);
            if (!isTargetStack(s)) continue;
            // 保留第一组目标方块在快捷栏作为垫脚方块（供 Baritone 垫方块/搭柱子），只清运多余的组
            if (!scaffoldKept) {
                scaffoldKept = true;
                continue;
            }
            if (!mainHasRoomFor(s)) continue; // can't relocate now; it'll go into the shulker during fill
            // Hotbar inventory index i is screen slot 36+i in the player's own screen handler;
            // shift-clicking it there moves the stack into the main inventory (slots 9-35).
            mc.interactionManager.clickSlot(mc.player.playerScreenHandler.syncId, 36 + i, 0, SlotActionType.QUICK_MOVE, mc.player);
            return true;
        }
        return false;
    }

    /**
     * The main-inventory index (9-35) of the first stack matching {@code pred}, or -1. In the player's own
     * screen handler this index equals the screen slot, so it's directly usable for a SWAP click.
     */
    private int mainSlotMatching(java.util.function.Predicate<ItemStack> pred) {
        var inv = mc.player.getInventory();
        for (int j = 9; j <= 35; j++) if (pred.test(inv.getStack(j))) return j;
        return -1;
    }

    /**
     * A hotbar slot (0-8) we can SWAP a staging item into without losing or disrupting gear: prefer a target
     * block (bulk haul), else any non-pinned item (a spare shulker / ender chest — these just move to the
     * main inventory, nothing lost). Tools, weapons, armour and food are pinned and never displaced. -1 if
     * the whole hotbar is pinned gear.
     */
    private int hotbarSwapSlot() {
        var inv = mc.player.getInventory();
        for (int i = 0; i <= 8; i++) if (isTargetStack(inv.getStack(i))) return i;     // displace a target first
        for (int i = 0; i <= 8; i++) {
            ItemStack s = inv.getStack(i);
            if (!s.isEmpty() && !isHotbarPinned(s)) return i;                            // else a spare shulker/echest
        }
        return -1;
    }

    /**
     * Items kept in the hotbar (never displaced to stage something): food (for AutoEat) and anything with
     * durability (tools / weapons / armour). Targets, shulkers and ender chests are NOT pinned.
     */
    private boolean isHotbarPinned(ItemStack s) {
        return s.contains(DataComponentTypes.FOOD) || s.isDamageable();
    }

    /**
     * True if the main inventory (slots 9-35) has an empty slot or a non-full stack matching {@code s}.
     */
    private boolean mainHasRoomFor(ItemStack s) {
        var inv = mc.player.getInventory();
        for (int i = 9; i <= 35; i++) {
            ItemStack m = inv.getStack(i);
            if (m.isEmpty()) return true;
            if (ItemStack.areItemsAndComponentsEqual(m, s) && m.getCount() < m.getMaxCount()) return true;
        }
        return false;
    }

    /**
     * Hunger pause: while MINING, Baritone's quarry re-selects the pickaxe and forces an attack click
     * every tick, which cancels any bite AutoEat starts — so the bot loops eating/breaking and never
     * refills. When food dips to the threshold we release the quarry (caller pauses) so the eat
     * completes, and hold until we're full again (hysteresis, so we don't flap on every single bite).
     * No-op when there's nothing edible to eat — pausing then would just stall the run.
     */
    private boolean hungerPauseActive() {
        if (!pauseToEat.get()) {
            wantToEat = false;
            return false;
        }
        int food = mc.player.getHungerManager().getFoodLevel();
        if (wantToEat) {
            if (food >= 20) wantToEat = false;                       // fully fed -> resume
        } else if (food <= eatBelowHunger.get() && hasEdibleFood()) {
            wantToEat = true;                                        // dipped to threshold, food on hand -> pause
        }
        return wantToEat;
    }

    /**
     * True if the inventory holds any edible food (so a hunger pause can actually accomplish a refill).
     */
    private boolean hasEdibleFood() {
        for (int i = 0; i < 36; i++) {
            ItemStack s = mc.player.getInventory().getStack(i);
            if (!s.isEmpty() && s.contains(DataComponentTypes.FOOD)) return true;
        }
        return false;
    }

    private boolean isHazard() {
        // lava adjacency
        BlockPos p = mc.player.getBlockPos();
        for (Direction d : Direction.values()) {
            if (mc.world.getBlockState(p.offset(d)).getBlock() == Blocks.LAVA) return true;
        }
        // nearby non-self player
        if (hazardPlayerRange.get() > 0) {
            for (var pe : mc.world.getPlayers()) {
                if (pe == mc.player) continue;
                if (pe.distanceTo(mc.player) <= hazardPlayerRange.get()) return true;
            }
        }
        return false;
    }

    @Override
    public String getInfoString() {
        if (state == State.PAUSED && wantToEat) return "已暂停（进食中）";
        if (state == State.COLLECT) return "正在收集掉落物";
        if (state == State.UNSTICK) return "脱困（手动破坏）";
        if (state == State.SELECT) return "选择 " + (corner1 == null ? "第 1 个角" : "第 2 个角");
        if (state == State.RESTOCK) return "补充工具 " + restockPhase.name().toLowerCase();
        if (state == State.FOOD_RESTOCK) return "补充食物 " + foodPhase.name().toLowerCase();
        if (state == State.DEPOSIT) return "存放物资 " + depositPhase.name().toLowerCase();
        if (areaLimited && state == State.MINING)
            return String.format("挖掘 y%d..%d  区块 %d/%d", curLayerBottomY(), curLayerTopY, areaChunksDone, areaChunksTotal);
        return state.name();
    }
}
