package ru.alexey.autodiamond;

import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keybinding.v1.KeyBindingHelper;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.block.BlockState;
import net.minecraft.block.Blocks;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.network.ClientPlayerEntity;
import net.minecraft.client.option.KeyBinding;
import net.minecraft.client.util.InputUtil;
import net.minecraft.client.world.ClientWorld;
import net.minecraft.entity.ItemEntity;
import net.minecraft.entity.player.PlayerInventory;
import net.minecraft.item.ItemStack;
import net.minecraft.registry.tag.FluidTags;
import net.minecraft.text.Text;
import net.minecraft.util.Hand;
import net.minecraft.util.Identifier;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Box;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.Vec3d;
import net.minecraft.world.chunk.ChunkSection;
import net.minecraft.world.chunk.WorldChunk;
import org.lwjgl.glfw.GLFW;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.*;

public class AutoDiamondClient implements ClientModInitializer {
    public static final int MAX_RADIUS = 10000;
    private static final double REACH = 4.5;
    private static final DateTimeFormatter FMT = DateTimeFormatter.ofPattern("HH:mm:ss");

    // настройки (меняются в меню)
    public static int radius = 64;
    public static boolean enabled = false;
    public static boolean safeMode = true;
    public static int minedTotal = 0;
    public static final List<String> LOG = new ArrayList<>();
    /** Что подобрано за текущую сессию (название -> количество). */
    public static final Map<String, Integer> SESSION = new LinkedHashMap<>();

    private static KeyBinding.Category CATEGORY;
    private static KeyBinding toggleKey, menuKey;

    // состояние работы
    private static BlockPos target;
    private static final Set<BlockPos> blacklist = new HashSet<>();
    private static int scanCooldown = 0, stuckTicks = 0;
    private static boolean noneLogged = false, keysHeld = false;
    private static Vec3d lastPos = Vec3d.ZERO;
    private static long tickCounter = 0;

    // сбор выпавших предметов
    private static boolean collecting = false;
    private static BlockPos collectCenter = BlockPos.ORIGIN;
    private static long collectStart = 0, collectUntil = 0;

    // отслеживание подбора
    private static Map<String, Integer> prevInv = null;

    @Override
    public void onInitializeClient() {
        CATEGORY = KeyBinding.Category.create(Identifier.of("autodiamond", "main"));
        toggleKey = KeyBindingHelper.registerKeyBinding(new KeyBinding(
                "key.autodiamond.toggle", InputUtil.Type.KEYSYM, GLFW.GLFW_KEY_R, CATEGORY));
        menuKey = KeyBindingHelper.registerKeyBinding(new KeyBinding(
                "key.autodiamond.menu", InputUtil.Type.KEYSYM, GLFW.GLFW_KEY_G, CATEGORY));
        ClientTickEvents.END_CLIENT_TICK.register(AutoDiamondClient::tick);
    }

    // ---------- логи ----------
    public static void log(String msg) {
        String line = LocalTime.now().format(FMT) + " " + msg;
        synchronized (LOG) {
            LOG.add(line);
            if (LOG.size() > 300) LOG.remove(0);
        }
        try {
            Path f = FabricLoader.getInstance().getConfigDir().resolve("autodiamond.log");
            Files.writeString(f, line + System.lineSeparator(), StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (IOException ignored) {
        }
    }

    private static String fmt(BlockPos p) {
        return p.getX() + " " + p.getY() + " " + p.getZ();
    }

    private static Vec3d pos(ClientPlayerEntity p) {
        return new Vec3d(p.getX(), p.getY(), p.getZ());
    }

    /** Одна строка для меню: что подобрано за сессию. */
    public static String pickupSummary() {
        synchronized (SESSION) {
            if (SESSION.isEmpty()) return "Подобрано: пока ничего";
            List<Map.Entry<String, Integer>> list = new ArrayList<>(SESSION.entrySet());
            list.sort((a, b) -> b.getValue() - a.getValue());
            StringBuilder sb = new StringBuilder("Подобрано: ");
            for (int i = 0; i < list.size(); i++) {
                if (i > 0) sb.append(", ");
                sb.append(list.get(i).getKey()).append(" x").append(list.get(i).getValue());
            }
            return sb.toString();
        }
    }

    // ---------- включение / выключение ----------
    public static void setEnabled(boolean on) {
        MinecraftClient mc = MinecraftClient.getInstance();
        enabled = on;
        target = null;
        collecting = false;
        scanCooldown = 0;
        noneLogged = false;
        if (on) {
            blacklist.clear();
            synchronized (SESSION) {
                SESSION.clear();
            }
            log("Старт. Радиус " + radius + ", безопасный режим: " + (safeMode ? "да" : "нет"));
            int view = (mc.options.getViewDistance().getValue() + 1) * 16;
            if (radius > view) {
                log("Радиус больше дальности прорисовки (" + view + " блоков): виден только загруженный мир");
            }
        } else {
            log("Стоп. Добыто руды всего: " + minedTotal);
            releaseKeys(mc);
        }
        if (mc.player != null) {
            mc.player.sendMessage(Text.literal("AutoDiamond: " + (on ? "ВКЛ" : "ВЫКЛ")), true);
        }
    }

    // ---------- главный тик ----------
    private static void tick(MinecraftClient mc) {
        tickCounter++;
        while (menuKey.wasPressed()) mc.setScreen(new AutoDiamondScreen());
        while (toggleKey.wasPressed()) setEnabled(!enabled);

        ClientPlayerEntity p = mc.player;
        ClientWorld w = mc.world;
        if (p == null || w == null) {
            prevInv = null;
            return;
        }

        trackPickups(mc, p);

        if (!enabled || mc.interactionManager == null || mc.currentScreen != null) {
            releaseKeys(mc);
            return;
        }

        if (safeMode) {
            if (p.getHealth() < 8f) {
                log("Здоровье меньше 4 сердец, остановка");
                setEnabled(false);
                return;
            }
            if (p.isInLava() || p.isOnFire()) {
                log("Горим или в лаве, остановка");
                setEnabled(false);
                return;
            }
        }

        // руда добыта?
        if (target != null && w.isChunkLoaded(target) && !isDiamond(w.getBlockState(target))) {
            minedTotal++;
            log("Руда добыта: " + fmt(target) + " (всего " + minedTotal + ")");
            collecting = true;
            collectCenter = target;
            collectStart = tickCounter;
            collectUntil = tickCounter + 240;
            target = null;
            stuckTicks = 0;
            lastPos = pos(p);
        }

        // идём за выпавшими предметами
        if (collecting) {
            ItemEntity it = nearestItem(w, p, collectCenter, 12);
            if (tickCounter > collectUntil) {
                collecting = false;
                log("Сбор предметов: время вышло");
            } else if (it == null) {
                if (tickCounter - collectStart > 12) {
                    collecting = false;
                    log("Предметы собраны");
                } else {
                    releaseKeys(mc);
                    return;
                }
            } else {
                navigate(mc, p, w, new Vec3d(it.getX(), it.getY(), it.getZ()), it.getBlockPos(), true);
                return;
            }
        }

        if (target == null) {
            releaseKeys(mc);
            if (scanCooldown > 0) {
                scanCooldown--;
                return;
            }
            target = findTarget(mc, w, p);
            if (target == null) {
                scanCooldown = 40;
                if (!noneLogged) {
                    log("Руда не найдена в радиусе " + radius + " (виден только загруженный мир)");
                    noneLogged = true;
                }
                return;
            }
            noneLogged = false;
            stuckTicks = 0;
            lastPos = pos(p);
            log("Цель: " + fmt(target) + ", дистанция " + (int) pos(p).distanceTo(Vec3d.ofCenter(target)));
        }
        navigate(mc, p, w, Vec3d.ofCenter(target), target, false);
    }

    // ---------- подбор предметов в реальном времени ----------
    private static void trackPickups(MinecraftClient mc, ClientPlayerEntity p) {
        PlayerInventory inv = p.getInventory();
        Map<String, Integer> cur = new HashMap<>();
        for (int i = 0; i < inv.size(); i++) {
            ItemStack st = inv.getStack(i);
            if (st.isEmpty()) continue;
            cur.merge(st.getItem().getName().getString(), st.getCount(), Integer::sum);
        }
        boolean screenOk = mc.currentScreen == null || mc.currentScreen instanceof AutoDiamondScreen;
        if (prevInv != null && screenOk) {
            for (Map.Entry<String, Integer> e : cur.entrySet()) {
                int diff = e.getValue() - prevInv.getOrDefault(e.getKey(), 0);
                if (diff > 0) {
                    synchronized (SESSION) {
                        SESSION.merge(e.getKey(), diff, Integer::sum);
                    }
                    if (enabled) log("Подобрано: " + e.getKey() + " x" + diff);
                }
            }
        }
        prevInv = cur;
    }

    private static ItemEntity nearestItem(ClientWorld w, ClientPlayerEntity p, BlockPos center, int r) {
        Box box = new Box(center).expand(r);
        ItemEntity best = null;
        double bd = Double.MAX_VALUE;
        for (ItemEntity it : w.getEntitiesByClass(ItemEntity.class, box, e -> !e.isRemoved())) {
            double d = it.squaredDistanceTo(p);
            if (d < bd) {
                bd = d;
                best = it;
            }
        }
        return best;
    }

    // ---------- навигация и добыча ----------
    private static void navigate(MinecraftClient mc, ClientPlayerEntity p, ClientWorld w,
                                 Vec3d c, BlockPos goal, boolean collect) {
        Vec3d me = pos(p);
        if (me.squaredDistanceTo(lastPos) > 0.09) {
            lastPos = me;
            stuckTicks = 0;
        } else if (++stuckTicks > (collect ? 120 : 400)) {
            fail(mc, collect ? "предмет не достать" : "застряли");
            return;
        }

        Vec3d eye = p.getEyePos();

        if (collect) {
            if (safeMode && hazard(w, goal)) {
                fail(mc, "предмет у лавы");
                return;
            }
            double hx = c.x - me.x, hz = c.z - me.z;
            if (Math.sqrt(hx * hx + hz * hz) < 0.7 && Math.abs(c.y - me.y) < 1.5) {
                releaseKeys(mc); // стоим, предмет сам подлетит
                return;
            }
        } else if (eye.distanceTo(c) <= REACH) {
            if (safeMode && hazard(w, goal)) {
                fail(mc, "руда рядом с лавой");
                return;
            }
            releaseKeys(mc);
            lookAt(p, c.subtract(eye));
            mine(mc, p, w, goal);
            return;
        }

        // далеко: прокладываем туннель к цели
        BlockPos feet = p.getBlockPos();
        Vec3d d = c.subtract(me);
        int dy = goal.getY() - feet.getY();
        boolean climb = dy > 1, descend = dy < -1;
        boolean straightDown = descend && Math.abs(d.x) < 0.8 && Math.abs(d.z) < 0.8;
        boolean xAxis = Math.abs(d.x) >= Math.abs(d.z);
        int sx = xAxis ? (d.x >= 0 ? 1 : -1) : 0;
        int sz = xAxis ? 0 : (d.z >= 0 ? 1 : -1);
        BlockPos ahead = feet.add(sx, 0, sz);

        List<BlockPos> cells = new ArrayList<>();
        if (straightDown) {
            cells.add(feet.down());
        } else {
            if (!climb) cells.add(ahead);
            cells.add(ahead.up());
            if (climb) {
                cells.add(ahead.up(2));
                cells.add(feet.up(2));
            }
            if (descend) cells.add(ahead.down());
        }

        for (BlockPos cell : cells) {
            BlockState s = w.getBlockState(cell);
            if (s.isAir()) continue;
            if (!s.getFluidState().isEmpty()) {
                if (safeMode) {
                    fail(mc, "жидкость на пути");
                    return;
                }
                continue;
            }
            if (s.getHardness(w, cell) < 0) {
                fail(mc, "неразрушаемый блок на пути");
                return;
            }
            if (safeMode && hazard(w, cell)) {
                fail(mc, "лава рядом с путём");
                return;
            }
            setKeys(mc, false, false, false, false);
            mine(mc, p, w, cell);
            return;
        }

        if (straightDown) {
            setKeys(mc, false, false, false, false); // яма вырыта, падаем
            return;
        }

        if (safeMode && !floorOk(w, ahead)) {
            fail(mc, "обрыв или жидкость впереди");
            return;
        }

        float yaw = (float) Math.toDegrees(Math.atan2(-sx, sz));
        p.setYaw(yaw);
        p.setPitch(10f);

        // центрирование по перпендикулярной оси, чтобы не цепляться за стены туннеля
        double ox = xAxis ? 0 : feet.getX() + 0.5 - p.getX();
        double oz = xAxis ? feet.getZ() + 0.5 - p.getZ() : 0;
        double rad = Math.toRadians(yaw);
        double lateral = ox * (-Math.cos(rad)) + oz * (-Math.sin(rad));
        boolean right = lateral > 0.12, left = lateral < -0.12;
        boolean forward = Math.abs(lateral) < 0.3;
        boolean jump = p.isOnGround() && (climb || p.horizontalCollision);
        setKeys(mc, forward, left, right, jump);
    }

    private static void fail(MinecraftClient mc, String reason) {
        if (collecting) {
            log("Сбор прерван: " + reason);
            collecting = false;
        } else if (target != null) {
            log("Пропуск цели " + fmt(target) + ": " + reason);
            blacklist.add(target);
            target = null;
            scanCooldown = 0;
        }
        releaseKeys(mc);
    }

    private static void mine(MinecraftClient mc, ClientPlayerEntity p, ClientWorld w, BlockPos pos) {
        equipBestTool(p, w.getBlockState(pos));
        Vec3d v = p.getEyePos().subtract(Vec3d.ofCenter(pos));
        Direction side = Direction.getFacing(v.x, v.y, v.z);
        mc.interactionManager.updateBlockBreakingProgress(pos, side);
        p.swingHand(Hand.MAIN_HAND);
    }

    private static void equipBestTool(ClientPlayerEntity p, BlockState state) {
        float best = 1f;
        int slot = -1;
        for (int i = 0; i < 9; i++) {
            float sp = p.getInventory().getStack(i).getMiningSpeedMultiplier(state);
            if (sp > best) {
                best = sp;
                slot = i;
            }
        }
        if (slot >= 0) p.getInventory().setSelectedSlot(slot);
    }

    // ---------- поиск руды ----------
    private static boolean isDiamond(BlockState s) {
        return s.isOf(Blocks.DIAMOND_ORE) || s.isOf(Blocks.DEEPSLATE_DIAMOND_ORE);
    }

    private static BlockPos findTarget(MinecraftClient mc, ClientWorld w, ClientPlayerEntity p) {
        Vec3d me = pos(p);
        int r = radius;
        // дальше прорисовки чанков всё равно нет, не гоняем цикл по пустоте
        int scanR = Math.min(r, (mc.options.getViewDistance().getValue() + 2) * 16);
        BlockPos pp = p.getBlockPos();
        int cxMin = (pp.getX() - scanR) >> 4, cxMax = (pp.getX() + scanR) >> 4;
        int czMin = (pp.getZ() - scanR) >> 4, czMax = (pp.getZ() + scanR) >> 4;
        BlockPos best = null;
        double bestD = Double.MAX_VALUE;

        for (int cx = cxMin; cx <= cxMax; cx++) {
            for (int cz = czMin; cz <= czMax; cz++) {
                WorldChunk ch = w.getChunkManager().getWorldChunk(cx, cz);
                if (ch == null) continue;
                ChunkSection[] secs = ch.getSectionArray();
                for (int i = 0; i < secs.length; i++) {
                    ChunkSection sec = secs[i];
                    if (sec == null || sec.isEmpty() || !sec.hasAny(AutoDiamondClient::isDiamond)) continue;
                    int baseY = ch.getBottomY() + i * 16;
                    for (int x = 0; x < 16; x++) {
                        for (int y = 0; y < 16; y++) {
                            for (int z = 0; z < 16; z++) {
                                if (!isDiamond(sec.getBlockState(x, y, z))) continue;
                                BlockPos bp = new BlockPos(cx * 16 + x, baseY + y, cz * 16 + z);
                                if (blacklist.contains(bp)) continue;
                                double d = me.distanceTo(Vec3d.ofCenter(bp));
                                if (d <= r && d < bestD) {
                                    bestD = d;
                                    best = bp;
                                }
                            }
                        }
                    }
                }
            }
        }
        return best;
    }

    // ---------- безопасность ----------
    private static boolean isLava(ClientWorld w, BlockPos pos) {
        return w.getBlockState(pos).getFluidState().isIn(FluidTags.LAVA);
    }

    /** Лава в самом блоке или в любом из 6 соседей. */
    private static boolean hazard(ClientWorld w, BlockPos pos) {
        if (isLava(w, pos)) return true;
        for (Direction dir : Direction.values()) {
            if (isLava(w, pos.offset(dir))) return true;
        }
        return false;
    }

    /** Под клеткой в пределах 3 блоков есть твёрдый пол, и нет лавы/воды. */
    private static boolean floorOk(ClientWorld w, BlockPos pos) {
        for (int i = 0; i < 4; i++) {
            BlockPos q = pos.down(i);
            BlockState s = w.getBlockState(q);
            if (!s.getFluidState().isEmpty()) return false;
            if (!s.getCollisionShape(w, q).isEmpty()) return true;
        }
        return false;
    }

    // ---------- управление ----------
    private static void lookAt(ClientPlayerEntity p, Vec3d v) {
        p.setYaw((float) Math.toDegrees(Math.atan2(-v.x, v.z)));
        p.setPitch((float) -Math.toDegrees(Math.atan2(v.y, Math.sqrt(v.x * v.x + v.z * v.z))));
    }

    private static void setKeys(MinecraftClient mc, boolean fwd, boolean left, boolean right, boolean jump) {
        mc.options.forwardKey.setPressed(fwd);
        mc.options.leftKey.setPressed(left);
        mc.options.rightKey.setPressed(right);
        mc.options.jumpKey.setPressed(jump);
        keysHeld = true;
    }

    private static void releaseKeys(MinecraftClient mc) {
        if (!keysHeld) return;
        mc.options.forwardKey.setPressed(false);
        mc.options.leftKey.setPressed(false);
        mc.options.rightKey.setPressed(false);
        mc.options.jumpKey.setPressed(false);
        keysHeld = false;
    }
}
