package com.github.mikumiku.addon.modules;

import com.github.mikumiku.addon.BaseModule;
import com.github.mikumiku.addon.util.EmojiSelector;
import meteordevelopment.meteorclient.events.game.ReceiveMessageEvent;
import meteordevelopment.meteorclient.events.world.TickEvent;
import meteordevelopment.meteorclient.settings.*;
import meteordevelopment.meteorclient.utils.player.ChatUtils;
import meteordevelopment.orbit.EventHandler;

import java.util.*;

/**
 * 自动发言：按固定毫秒间隔、窗口限额循环发送消息列表。
 */
public class AutoChat extends BaseModule {

    public AutoChat() {
        super("自动发言", "按间隔与窗口限额自动循环发送聊天消息");
    }

    private final SettingGroup sgGeneral = settings.getDefaultGroup();
    private final SettingGroup sgMessage = settings.createGroup("消息");

    //--------------------General--------------------//

    private final Setting<Integer> interval = sgGeneral.add(new IntSetting.Builder()
        .name("基础间隔")
        .description("两条消息之间的最小间隔，单位毫秒。")
        .defaultValue(3000)
        .min(0)
        .max(600000)
        .sliderRange(0, 60000)
        .build()
    );

    private final Setting<Integer> windowLimit = sgGeneral.add(new IntSetting.Builder()
        .name("窗口条数限制")
        .description("窗口时长内最多发送的条数，0 表示不限制。")
        .defaultValue(20)
        .min(0)
        .sliderRange(0, 1000)
        .build()
    );

    private final Setting<Integer> windowSeconds = sgGeneral.add(new IntSetting.Builder()
        .name("窗口时长")
        .description("限流窗口时长，单位秒。例如 600 秒内最多发送 窗口条数限制 条，发满后等最早一条过期再继续。")
        .defaultValue(600)
        .min(1)
        .max(86400)
        .sliderRange(10, 3600)
        .build()
    );

    private final Setting<SendOrder> order = sgGeneral.add(new EnumSetting.Builder<SendOrder>()
        .name("发送策略")
        .description("消息列表的取用顺序。")
        .defaultValue(SendOrder.Random)
        .build()
    );

    private final Setting<Boolean> appendSuffix = sgGeneral.add(new BoolSetting.Builder()
        .name("追加随机后缀")
        .description("在消息末尾追加一串随机字符，避开重复消息检测。")
        .defaultValue(true)
        .build()
    );

    private final Setting<Integer> suffixLength = sgGeneral.add(new IntSetting.Builder()
        .name("后缀位数")
        .description("随机后缀的字符个数。")
        .defaultValue(6)
        .min(1)
        .max(32)
        .sliderRange(1, 16)
        .visible(() -> appendSuffix.get())
        .build()
    );

    private final Setting<Boolean> insertEmoji = sgGeneral.add(new BoolSetting.Builder()
        .name("插入随机emoji")
        .description("在消息字符之间乱序插入随机 emoji，例如 测试文本 -> 测😀试😂文😍本。")
        .defaultValue(false)
        .build()
    );

    private final Setting<Boolean> confirmEcho = sgGeneral.add(new BoolSetting.Builder()
        .name("检测回显")
        .description("发送后监听公屏，按尾部匹配确认消息是否真的发出去了；服务器不回显自己的消息时可以关掉。")
        .defaultValue(true)
        .build()
    );

    //--------------------Message--------------------//

    private final Setting<String> importText = sgMessage.add(new StringSetting.Builder()
        .name("一键导入")
        .description("粘贴用 | 分隔的消息，tick 内自动导入到消息列表并清空此设置。")
        .defaultValue("")
        .build()
    );

    private final Setting<List<String>> prefixes = sgMessage.add(new StringListSetting.Builder()
        .name("前缀列表")
        .description("发送时随机选一条作为前缀，列表为空则不加前缀。")
        .defaultValue(List.of(">", "*", "^", "="))
        .build()
    );

    private final Setting<List<String>> messages = sgMessage.add(new StringListSetting.Builder()
        .name("消息列表")
        .description("要循环发送的消息，每行一条。")
        .defaultValue(List.of("测试消息1", "测试消息2", "测试消息3"))
        .build()
    );

    public enum SendOrder {
        Random,
        Sequence,
    }

    private static final String SUFFIX_CHARS = "abcdefghijklmnopqrstuvwxyz0123456789";

    private static final int MAX_CHAT_LENGTH = 256;

    /**
     * 发送后等待公屏回显的最长时间
     */
    private static final long CONFIRM_TIMEOUT_MS = 5000;

    private final Random random = new Random();
    private final Deque<Long> sendTimes = new ArrayDeque<>();
    private final Deque<PendingMessage> pending = new ArrayDeque<>();

    private long lastSendMs = 0;
    private int sequenceIndex = 0;
    private int lastPicked = -1;
    private int sendCount = 0;

    @Override
    public void onActivate() {
        super.onActivate();
        sendTimes.clear();
        pending.clear();
        lastSendMs = 0;
        sequenceIndex = 0;
        lastPicked = -1;
        sendCount = 0;

        if (messages.get().isEmpty()) {
            warning("消息列表为空，请添加消息或使用 一键导入。");
        }
    }

    @Override
    public void onDeactivate() {
        super.onDeactivate();
        sendTimes.clear();
        pending.clear();
    }

    @EventHandler
    private void onTick(TickEvent.Pre event) {
        if (mc.player == null || mc.world == null || mc.getNetworkHandler() == null) {
            return;
        }

        importMessages();

        long now = System.currentTimeMillis();
        expirePending(now);

        int windowMs = windowSeconds.get() * 1000;
        while (!sendTimes.isEmpty() && now - sendTimes.peekFirst() >= windowMs) {
            sendTimes.pollFirst();
        }

        if (now - lastSendMs < interval.get()) {
            return;
        }

        // 窗口已满，等最早一条过期后再继续
        int limit = windowLimit.get();
        if (limit > 0 && sendTimes.size() >= limit) {
            return;
        }

        String message = pickMessage();
        if (message == null) {
            return;
        }

        String prefix = pickPrefix();
        String body = decorate(message);
        String output = applyPrefix(prefix, body);
        ChatUtils.sendPlayerMsg(output);

        lastSendMs = now;
        sendTimes.addLast(now);

        sendCount++;
        info("第 %d 次 已发送: %s", sendCount, output);

        if (confirmEcho.get()) {
            pending.addLast(new PendingMessage(sendCount, output, stripPrefix(output, prefix), now));
        }
    }

    /**
     * 监听公屏回显，确认消息是否真的发出去了。
     */
    @EventHandler
    private void onReceiveMessage(ReceiveMessageEvent event) {
        if (pending.isEmpty()) {
            return;
        }

        String echo = event.getMessage().getString();

        Iterator<PendingMessage> iterator = pending.iterator();
        while (iterator.hasNext()) {
            PendingMessage message = iterator.next();
            if (matches(echo, message)) {
                iterator.remove();
                info("第 %d 次 尾部确认", message.number);
                return;
            }
        }
    }

    /**
     * 超过确认时间仍未在公屏看到回显的，视为没有发出去。
     */
    private void expirePending(long now) {
        while (!pending.isEmpty() && now - pending.peekFirst().sentAt >= CONFIRM_TIMEOUT_MS) {
            PendingMessage message = pending.pollFirst();
            warning("第 %d 次 未检测到公屏回显: %s", message.number, message.payload);
        }
    }

    /**
     * 尾部确认：先去掉前缀，再要求收到的行以正文结尾。
     */
    private boolean matches(String echo, PendingMessage message) {
        return !message.tail.isEmpty() && echo.endsWith(message.tail);
    }

    private record PendingMessage(int number, String payload, String tail, long sentAt) {
    }

    /**
     * 检测 一键导入 设置，把 | 分隔的内容并入消息列表后清空。
     */
    private void importMessages() {
        String raw = importText.get();
        if (raw == null || raw.isBlank()) {
            return;
        }

        LinkedHashSet<String> imported = new LinkedHashSet<>();
        for (String part : raw.split("[|\\r\\n]")) {
            String message = part.trim();
            if (!message.isEmpty()) {
                imported.add(message);
            }
        }

        if (!imported.isEmpty()) {
            List<String> list = new ArrayList<>(messages.get());
            int added = 0;
            for (String message : imported) {
                if (!list.contains(message)) {
                    list.add(message);
                    added++;
                }
            }

            if (added > 0) {
                messages.set(list);
                info("导入 %d 条消息，当前共 %d 条。", added, list.size());
            } else {
                warning("导入的消息已全部存在，未新增。");
            }
        }

        importText.set("");
    }

    private String pickMessage() {
        List<String> list = messages.get();
        if (list.isEmpty()) {
            return null;
        }

        if (order.get() == SendOrder.Sequence) {
            for (int i = 0; i < list.size(); i++) {
                int index = (sequenceIndex + i) % list.size();
                String message = list.get(index);
                if (!message.isBlank()) {
                    sequenceIndex = (index + 1) % list.size();
                    return message;
                }
            }
            return null;
        }

        int size = list.size();
        if (size == 1) {
            return list.get(0).isBlank() ? null : list.get(0);
        }

        for (int i = 0; i < size; i++) {
            int index = random.nextInt(size);
            if (index == lastPicked) {
                index = (index + 1) % size;
            }
            lastPicked = index;

            String message = list.get(index);
            if (!message.isBlank()) {
                return message;
            }
        }
        return null;
    }

    private String decorate(String message) {
        String output = message;

        if (insertEmoji.get()) {
            output = sprinkleEmoji(output);
        }
        if (appendSuffix.get()) {
            output = output + " " + randomSuffix(suffixLength.get());
        }

        return truncate(output);
    }

    /**
     * 拼上前缀，返回实际发送的内容。
     */
    private String applyPrefix(String prefix, String body) {
        if (prefix == null) {
            return body;
        }
        return truncate(prefix.endsWith(" ") ? prefix + body : prefix + " " + body);
    }

    /**
     * 取回显比对用的正文（去掉前缀）。
     */
    private static String stripPrefix(String output, String prefix) {
        if (prefix == null || !output.startsWith(prefix)) {
            return output;
        }
        return output.substring(prefix.length()).trim();
    }

    /**
     * 前缀列表随机取一条，列表为空或全是空行时不加前缀。
     */
    private String pickPrefix() {
        List<String> list = prefixes.get();
        if (list.isEmpty()) {
            return null;
        }

        int size = list.size();
        int start = random.nextInt(size);
        for (int i = 0; i < size; i++) {
            String prefix = list.get((start + i) % size).trim();
            if (!prefix.isEmpty()) {
                return prefix;
            }
        }
        return null;
    }

    /**
     * 在每两个字符之间插入一个随机 emoji。
     */
    private String sprinkleEmoji(String text) {
        int[] codePoints = text.codePoints().toArray();
        if (codePoints.length < 2) {
            return text;
        }

        StringBuilder sb = new StringBuilder(text.length() * 2);
        for (int i = 0; i < codePoints.length; i++) {
            sb.appendCodePoint(codePoints[i]);
            if (i < codePoints.length - 1) {
                sb.append(EmojiSelector.getRandomEmoji());
            }
        }
        return sb.toString();
    }

    private String randomSuffix(int length) {
        StringBuilder sb = new StringBuilder(length);
        for (int i = 0; i < length; i++) {
            sb.append(SUFFIX_CHARS.charAt(random.nextInt(SUFFIX_CHARS.length())));
        }
        return sb.toString();
    }

    /**
     * 服务端超过 256 字符会踢出/拒绝，这里安全截断并避免切断代理对。
     */
    private String truncate(String text) {
        if (text.length() <= MAX_CHAT_LENGTH) {
            return text;
        }

        int end = MAX_CHAT_LENGTH;
        if (Character.isHighSurrogate(text.charAt(end - 1))) {
            end--;
        }
        return text.substring(0, end);
    }
}
