package com.github.mikumiku.addon.modules;

import com.github.mikumiku.addon.BaseModule;
import com.github.mikumiku.addon.util.Via;
import meteordevelopment.meteorclient.events.world.TickEvent;
import meteordevelopment.meteorclient.settings.*;
import meteordevelopment.orbit.EventHandler;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.network.ClientPlayerEntity;
import net.minecraft.entity.Entity;
import net.minecraft.entity.EntityType;
import net.minecraft.network.packet.c2s.play.PlayerMoveC2SPacket;
import net.minecraft.util.Hand;
import net.minecraft.util.math.MathHelper;
import net.minecraft.util.math.Vec3d;

public class AutoMinecart extends BaseModule {
    private final SettingGroup sg = this.settings.getDefaultGroup();
    private final Setting<Double> range = this.sg
        .add(
            new DoubleSetting.Builder()
                .name("检测范围")
                .description("矿车中心与玩家的距离 ≤ 此值时自动上车（格）。服务端实体交互可达约 3 格，超过可能上不去。范围 1–6。")
                .defaultValue(3.0)
                .min(1.0)
                .max(6.0)
                .sliderMin(1.0)
                .sliderMax(6.0)
                .build()
        );

    private final Setting<Boolean> reboardOnDismount = this.sg
        .add(
            new BoolSetting.Builder()
                .name("下车立即重上")
                .description("玩家从矿车脱离（含自己主动潜行下车）后立即转向刚下的矿车再次坐上。关闭则只在矿车靠近时上车，不强制重上。")
                .defaultValue(true)
                .build()
        );
    private final Setting<Integer> reboardDelay = this.sg
        .add(
            new IntSetting.Builder()
                .name("重上延迟(tick)")
                .description("下车到尝试重上的最小间隔（游戏刻）。留一点时间等服务器处理脱离，避免包顺序冲突被忽略。范围 0–20。")
                .defaultValue(2)
                .min(0)
                .max(20)
                .sliderMin(0)
                .sliderMax(20)
                .visible(() -> this.reboardOnDismount.get())
                .build()
        );
    private final Setting<Integer> cooldown = this.sg
        .add(
            new IntSetting.Builder()
                .name("尝试冷却(tick)")
                .description("两次上车尝试之间的最小间隔（游戏刻）。防止上车未成功时狂发交互包。范围 2–60。")
                .defaultValue(10)
                .min(2)
                .max(60)
                .sliderMin(2)
                .sliderMax(60)
                .build()
        );
    private final Setting<Boolean> notify = this.sg
        .add(
            new BoolSetting.Builder()
                .name("提示")
                .description("每次尝试上车时在聊天栏提示一次（仅本地，不影响功能）。")
                .defaultValue(true)
                .build()
        );
    private long nextMountTick = 0L;
    private boolean wasRiding = false;
    private int lastCartId = -1;

    public AutoMinecart() {
        super("自动上矿车", "矿车到达玩家附近自动上车；下车（含自己下车）立即转向重上。Grim 安全。from：fuyi");
    }

    @Override
    public void onDeactivate() {
        this.nextMountTick = 0L;
        this.wasRiding = false;
        this.lastCartId = -1;
    }

    @EventHandler
    private void onTick(TickEvent.Post event) {
        if (this.isActive()) {
            MinecraftClient client = MinecraftClient.getInstance();
            ClientPlayerEntity player = client.player;

            if (player != null && client.world != null) {
                Entity veh = player.getVehicle();
                boolean ridingCart = veh != null && veh.getType() == EntityType.MINECART;

                if (ridingCart) {
                    this.lastCartId = veh.getId();
                    this.wasRiding = true;
                } else {
                    if (this.wasRiding) {
                        this.wasRiding = false;
                        if (this.reboardOnDismount.get() && this.lastCartId >= 0) {
                            this.nextMountTick = client.world.getTime() + this.reboardDelay.get();
                        }
                    }

                    if (client.world.getTime() >= this.nextMountTick) {
                        Entity best = this.findTarget(client, player);
                        if (best != null) {
                            Vec3d eye = player.getEyePos();
                            Vec3d center = best.getBoundingBox().getCenter();

                            double dx = center.x - eye.x;
                            double dy = center.y - eye.y;
                            double dz = center.z - eye.z;
                            double horiz = Math.sqrt(dx * dx + dz * dz);

                            float yaw = MathHelper.wrapDegrees((float) Math.toDegrees(Math.atan2(-dx, dz)));
                            float pitch = MathHelper.clamp((float) Math.toDegrees(Math.atan2(-dy, horiz)), -90.0F, 90.0F);

                            // 发送视角朝向数据
                            PlayerMoveC2SPacket.Full packet = Via.getFull(player.getX(), player.getY(), player.getZ(), yaw, pitch, player.isOnGround());
                            mc.getNetworkHandler().sendPacket(packet);

                            // 与矿车进行右键交互（上车）
                            client.interactionManager.interactEntity(player, best, Hand.MAIN_HAND);
                            this.nextMountTick = client.world.getTime() + this.cooldown.get();

                            if (this.notify.get()) {
                                double d = player.distanceTo(best);
                                String why = this.lastCartId >= 0 && best.getId() == this.lastCartId ? "重上刚下的矿车" : "附近矿车";
                                this.info("§b[自动上矿车] " + why + "，已发送上车交互（距离 " + String.format("%.1f", d) + " 格）");
                            }

                            this.lastCartId = -1;
                        }
                    }
                }
            }
        }
    }

    private Entity findTarget(MinecraftClient client, ClientPlayerEntity player) {
        Entity best = null;
        double bestDist = Double.MAX_VALUE;

        // 优先检查上一次坐过的矿车
        if (this.lastCartId >= 0) {
            Entity last = client.world.getEntityById(this.lastCartId);
            if (last != null && last.getType() == EntityType.MINECART && !last.isRemoved() && last.isAlive()) {
                double d = player.distanceTo(last);
                if (d <= this.range.get()) {
                    best = last;
                    bestDist = d;
                }
            }
        }

        // 遍历世界中的所有实体查找最近的矿车
        for (Entity e : client.world.getEntities()) {
            if (e != player && e != best && e.getType() == EntityType.MINECART && !e.isRemoved() && e.isAlive()) {
                double d = player.distanceTo(e);
                if (d <= this.range.get() && d < bestDist) {
                    bestDist = d;
                    best = e;
                }
            }
        }

        return best;
    }
}
