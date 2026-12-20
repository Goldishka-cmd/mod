package ru.alexey.autodiamond;

import net.minecraft.client.gui.DrawContext;
import net.minecraft.client.gui.screen.Screen;
import net.minecraft.client.gui.widget.ButtonWidget;
import net.minecraft.client.gui.widget.ClickableWidget;
import net.minecraft.client.gui.widget.SliderWidget;
import net.minecraft.text.Text;
import net.minecraft.util.Util;

import java.util.ArrayList;
import java.util.List;

public class AutoDiamondScreen extends Screen {
    private static final int PANEL_W = 300;
    private static final int[] PRESETS = {64, 500, 2000, 10000};

    private final long openTime = Util.getMeasuringTimeMs();
    private final List<ClickableWidget> animated = new ArrayList<>();
    private final List<Integer> baseY = new ArrayList<>();

    private double shownMined = AutoDiamondClient.minedTotal;
    private int lastMined = AutoDiamondClient.minedTotal;
    private long mineFlash = -10000;
    private int lastLogSize = -1;
    private long logChange = -10000;

    public AutoDiamondScreen() {
        super(Text.literal("AutoDiamond"));
    }

    // ---------- виджеты ----------
    private <T extends ClickableWidget> void add(T widget) {
        addDrawableChild(widget);
        animated.add(widget);
        baseY.add(widget.getY());
    }

    @Override
    protected void init() {
        animated.clear();
        baseY.clear();
        int x = width / 2 - 140;

        add(new RadiusSlider(x, 40, 280, 20));

        int pw = 67;
        for (int i = 0; i < PRESETS.length; i++) {
            final int v = PRESETS[i];
            add(ButtonWidget.builder(Text.literal(String.valueOf(v)), b -> {
                AutoDiamondClient.radius = v;
                clearAndInit();
            }).dimensions(x + i * (pw + 4), 64, pw, 20).build());
        }

        add(ButtonWidget.builder(enabledText(), b -> {
            AutoDiamondClient.setEnabled(!AutoDiamondClient.enabled);
            b.setMessage(enabledText());
        }).dimensions(x, 88, 280, 20).build());

        add(ButtonWidget.builder(safeText(), b -> {
            AutoDiamondClient.safeMode = !AutoDiamondClient.safeMode;
            AutoDiamondClient.log("Безопасный режим: " + (AutoDiamondClient.safeMode ? "вкл" : "выкл"));
            b.setMessage(safeText());
        }).dimensions(x, 112, 280, 20).build());

        add(ButtonWidget.builder(Text.literal("Очистить лог"), b -> {
            synchronized (AutoDiamondClient.LOG) {
                AutoDiamondClient.LOG.clear();
            }
        }).dimensions(x, 136, 138, 20).build());

        add(ButtonWidget.builder(Text.literal("Закрыть"), b -> close())
                .dimensions(x + 142, 136, 138, 20).build());
    }

    private static Text enabledText() {
        return Text.literal("Добыча: " + (AutoDiamondClient.enabled ? "ВКЛЮЧЕНА" : "выключена"));
    }

    private static Text safeText() {
        return Text.literal("Безопасная добыча (обход лавы): " + (AutoDiamondClient.safeMode ? "ДА" : "нет"));
    }

    @Override
    public boolean shouldPause() {
        return false;
    }

    // ---------- анимация ----------
    private static double ease(double t) {
        t = Math.max(0, Math.min(1, t));
        return 1 - Math.pow(1 - t, 3);
    }

    private static double rnd(int i, int salt) {
        double v = Math.sin(i * 12.9898 + salt * 78.233) * 43758.5453;
        return v - Math.floor(v);
    }

    private static int argb(int a, int rgb) {
        return (Math.max(0, Math.min(255, a)) << 24) | (rgb & 0xFFFFFF);
    }

    private static int lerp(int c1, int c2, double t) {
        t = Math.max(0, Math.min(1, t));
        int r = (int) (((c1 >> 16) & 255) * (1 - t) + ((c2 >> 16) & 255) * t);
        int g = (int) (((c1 >> 8) & 255) * (1 - t) + ((c2 >> 8) & 255) * t);
        int b = (int) ((c1 & 255) * (1 - t) + (c2 & 255) * t);
        return 0xFF000000 | (r << 16) | (g << 8) | b;
    }

    @Override
    public void renderBackground(DrawContext ctx, int mouseX, int mouseY, float delta) {
        super.renderBackground(ctx, mouseX, mouseY, delta);
        long now = Util.getMeasuringTimeMs();
        double open = ease((now - openTime) / 350.0);
        int cx = width / 2;
        int left = cx - PANEL_W / 2, right = cx + PANEL_W / 2;
        int top = 6, bottom = height - 6;

        // панель
        ctx.fill(left, top, right, bottom, argb((int) (170 * open), 0x0B1219));

        // пульсирующая рамка
        double pulse = 0.5 + 0.5 * Math.sin(now / 450.0);
        int border = argb((int) ((90 + 120 * pulse) * open), 0x40E0F0);
        ctx.fill(left, top, right, top + 1, border);
        ctx.fill(left, bottom - 1, right, bottom, border);
        ctx.fill(left, top, left + 1, bottom, border);
        ctx.fill(right - 1, top, right, bottom, border);

        // падающие алмазные искры
        for (int i = 0; i < 40; i++) {
            double speed = 0.015 + rnd(i, 1) * 0.03;
            int sx = left + 3 + (int) (rnd(i, 2) * (PANEL_W - 8));
            int span = bottom - top - 4;
            int sy = top + 2 + (int) (((now * speed) + rnd(i, 3) * span) % span);
            double tw = 0.5 + 0.5 * Math.sin(now / 280.0 + i);
            int size = rnd(i, 4) > 0.7 ? 3 : 2;
            ctx.fill(sx, sy, sx + size, sy + size, argb((int) ((40 + 140 * tw) * open), 0x6FF2FF));
        }
    }

    @Override
    public void render(DrawContext ctx, int mouseX, int mouseY, float delta) {
        long now = Util.getMeasuringTimeMs();

        // виджеты выезжают сверху по очереди
        for (int i = 0; i < animated.size(); i++) {
            double e = ease((now - openTime - i * 45L) / 350.0);
            ClickableWidget wdg = animated.get(i);
            wdg.setY(baseY.get(i) - (int) ((1 - e) * 24));
            wdg.setAlpha((float) e);
        }

        super.render(ctx, mouseX, mouseY, delta);

        int cx = width / 2;
        int left = cx - 140;
        double open = ease((now - openTime) / 350.0);

        // заголовок с переливом
        double wave = 0.5 + 0.5 * Math.sin(now / 400.0);
        int titleColor = lerp(0xFFFFFF, 0x55FFFF, wave);
        ctx.drawTextWithShadow(textRenderer, Text.literal("AutoDiamond"), left, 14, titleColor);

        // индикатор статуса
        boolean on = AutoDiamondClient.enabled;
        double blink = on ? 0.5 + 0.5 * Math.sin(now / 200.0) : 0.6;
        int dot = argb((int) (255 * (0.4 + 0.6 * blink)), on ? 0x55FF55 : 0xFF5555);
        ctx.fill(cx + 40, 16, cx + 47, 23, dot);
        ctx.drawTextWithShadow(textRenderer, Text.literal(on ? "РАБОТАЕТ" : "ОСТАНОВЛЕНО"),
                cx + 52, 14, on ? 0xFF55FF55 : 0xFFFF5555);

        // бегущий блик под заголовком
        int lineY = 28, lineW = 280;
        ctx.fill(left, lineY, left + lineW, lineY + 2, argb((int) (90 * open), 0x40E0F0));
        int hw = 50;
        int hx = left + (int) ((now / 6) % (lineW + hw)) - hw;
        int x1 = Math.max(left, hx), x2 = Math.min(left + lineW, hx + hw);
        if (x2 > x1) ctx.fill(x1, lineY, x2, lineY + 2, 0xFFFFFFFF);

        // счётчик добытой руды (плавно "накручивается")
        if (AutoDiamondClient.minedTotal != lastMined) {
            lastMined = AutoDiamondClient.minedTotal;
            mineFlash = now;
        }
        shownMined += (AutoDiamondClient.minedTotal - shownMined) * 0.15;
        int shown = (int) Math.round(shownMined);
        int counterColor = lerp(0x55FFFF, 0xFFFFFF, 1 - Math.min(1, (now - mineFlash) / 700.0));
        ctx.drawTextWithShadow(textRenderer, Text.literal("Руды добыто: " + shown), left, 164 - 0, counterColor);

        // что подобрано
        String summary = AutoDiamondClient.pickupSummary();
        ctx.drawTextWithShadow(textRenderer, textRenderer.trimToWidth(summary, 280), left, 176, 0xFFAAFFAA);

        // лог
        ctx.drawTextWithShadow(textRenderer, "Лог (файл config/autodiamond.log):", left, 192, 0xFFFFFF55);
        List<String> copy;
        synchronized (AutoDiamondClient.LOG) {
            copy = new ArrayList<>(AutoDiamondClient.LOG);
        }
        if (copy.size() != lastLogSize) {
            lastLogSize = copy.size();
            logChange = now;
        }
        int lines = Math.max(1, (height - 206 - 10) / 10);
        int from = Math.max(0, copy.size() - lines);
        int y = 206;
        for (int i = from; i < copy.size(); i++) {
            boolean newest = i == copy.size() - 1;
            int color = newest ? lerp(0x55FF55, 0xCCCCCC, (now - logChange) / 1500.0) : 0xFFCCCCCC;
            ctx.drawTextWithShadow(textRenderer, textRenderer.trimToWidth(copy.get(i), 280), left, y, color);
            y += 10;
        }
    }

    // ---------- слайдер радиуса (логарифмическая шкала 1..10000) ----------
    private static class RadiusSlider extends SliderWidget {
        private static final double LN_MAX = Math.log(AutoDiamondClient.MAX_RADIUS);

        RadiusSlider(int x, int y, int w, int h) {
            super(x, y, w, h, Text.empty(), Math.log(Math.max(1, AutoDiamondClient.radius)) / LN_MAX);
            updateMessage();
        }

        @Override
        protected void updateMessage() {
            setMessage(Text.literal("Радиус добычи: " + AutoDiamondClient.radius + " блоков"));
        }

        @Override
        protected void applyValue() {
            int r = (int) Math.round(Math.exp(value * LN_MAX));
            AutoDiamondClient.radius = Math.max(1, Math.min(AutoDiamondClient.MAX_RADIUS, r));
        }
    }
}
