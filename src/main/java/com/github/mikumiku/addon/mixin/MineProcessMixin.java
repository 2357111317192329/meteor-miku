package com.github.mikumiku.addon.mixin;

import baritone.api.utils.BlockOptionalMetaLookup;
import baritone.pathing.movement.CalculationContext;
import com.github.mikumiku.addon.mixinface.MagicMix;
import net.minecraft.block.BlockState;
import net.minecraft.util.math.BlockPos;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.List;

@Pseudo
@Mixin(targets = "baritone.process.MineProcess")
public class MineProcessMixin {

    // Meteor 官方 snapshot 有混淆，欄位叫 a；上游 / 自行編譯的 Baritone 叫 knownOreLocations。
    // 主名稱 + alias 讓兩種 jar 都能解析這個欄位。
    @Shadow(remap = false, aliases = {"knownOreLocations"})
    private List<BlockPos> a; // knownOreLocations

    // rescan 在未混淆版叫 rescan，在 Meteor 發佈的混淆版叫 a。
    // descriptor 中的 Minecraft 類別會由 Loom remap 成 intermediary 名稱；不要使用
    // remap=false 的純 descriptor，否則 BlockPos 會留在 Yarn 名稱而無法在遊戲中匹配。
    // 兩個 selector 都使用 {0,1}，讓不存在的另一個名稱不造成啟動時的 mixin 失敗。
    @Inject(
        method = {
            "rescan{0,1}(Ljava/util/List;Lbaritone/pathing/movement/CalculationContext;)V",
            "a{0,1}(Ljava/util/List;Lbaritone/pathing/movement/CalculationContext;)V"
        },
        at = @At("HEAD"),
        cancellable = true
    )
    private void onRescan(List<BlockPos> already, CalculationContext context, CallbackInfo ci) {
        if (MagicMix.oreSimBaritone()) {
            a = MagicMix.oreGoals;
            ci.cancel();
        }
    }

    // prune(...) 內的 filter.has(...) 被包在 lambda 裡：
    //   未混淆（自行編譯 / 上游）叫 lambda$prune$10；
    //   Meteor 發佈的混淆版叫 a。
    // 兩種寫法各自的取捨：
    //   1) 未混淆版只寫「方法名 + *」。名字不帶 descriptor，是因為 Loom 在編譯期的 mapping
    //      裡找不到 lambda$prune$10，會直接放棄 remap 這個 selector，descriptor 裡的 BlockPos
    //      就會停留在 yarn 名稱而在執行期對不上（執行期是 class_2338）。
    //      name-only 沒有 descriptor，就沒有 remap 問題。
    //   2) 混淆版 a(...) 存在於編譯期 mapping 中，所以寫完整 descriptor，Loom 會正確 remap 成 class_2338。
    //   3) 結尾的 * 是 Mixin 的 quantifier（Quantifier.ANY，min=0）：兩種 jar 一定有一種對不上，
    //      沒有 * 的話 Mixin 會因為「某個 selector 命中 0 個方法」直接丟錯。
    @Redirect(
        method = {
            "lambda$prune$10{0,1}",
            "a{0,1}(Lbaritone/pathing/movement/CalculationContext;Lbaritone/api/utils/BlockOptionalMetaLookup;Ljava/util/List;Lnet/minecraft/util/math/BlockPos;)Z"
        },
        at = @At(value = "INVOKE", target = "Lbaritone/api/utils/BlockOptionalMetaLookup;has(Lnet/minecraft/block/BlockState;)Z")
    )
    private static boolean onPruneStream(BlockOptionalMetaLookup instance, BlockState blockState) {
        if (!MagicMix.oreSimBaritone()) {
            return instance.has(blockState);
        }
        return !blockState.isAir();
    }

}
